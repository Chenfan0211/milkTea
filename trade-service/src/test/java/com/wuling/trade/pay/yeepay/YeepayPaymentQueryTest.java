package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class YeepayPaymentQueryTest {
    @Test void giftCardFundsGoDirectlyToPlatformAccount() {
        YeepayApiClient client=mock(YeepayApiClient.class);
        YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");
        when(props.getPlatformMerchantNo()).thenReturn("PLATFORM");
        when(props.notifyUrl(anyString())).thenAnswer(call -> "http://local" + call.getArgument(0));
        YeepayPaymentGateway gateway=new YeepayPaymentGateway(client,props,new ObjectMapper(),"wx-test");
        var response=mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code","OPR00000","token","TEST-TOKEN"));
        when(client.post(eq("/rest/v1.0/trade/order"),anyMap())).thenReturn(response);

        assertEquals("YEEPAY-TEST-TOKEN",gateway.prepay("GC1",100L));
        verify(client).post(eq("/rest/v1.0/trade/order"),argThat(params -> "REAL_TIME".equals(params.get("fundProcessType"))
                && "PLATFORM".equals(params.get("merchantNo")) && !params.containsKey("csUrl")));
    }

    @Test void storedValueRechargeNeedsClearingProofAndActualUndividedAmount() {
        YeepayApiClient client=mock(YeepayApiClient.class);
        YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");
        when(props.getPlatformMerchantNo()).thenReturn("PLATFORM");
        YeepayPaymentGateway gateway=new YeepayPaymentGateway(client,props,new ObjectMapper(),"wx-test");
        var response=mock(YopResponse.class);
        var result=new java.util.HashMap<>(Map.of("code","OPR00000","merchantNo","PLATFORM","orderId","CZ1","uniqueOrderNo","Y1", "status","SUCCESS","orderAmount","100.00","currencyCode","CNY"));
        result.put("clearStatus","PROCESSING"); result.put("fundProcessType","DELAY_SETTLE");
        result.put("ypSettleAmount","99.00"); result.put("unSplitAmount","99.00");
        when(response.getResult()).thenReturn(result);
        when(client.get(eq("/rest/v1.0/trade/order/query"),anyMap())).thenReturn(response);
        assertNull(gateway.queryStoredValueClearing("CZ1","Y1","PLATFORM",10000));
        result.put("clearStatus","SUCCESS");
        assertEquals(9900L,gateway.queryStoredValueClearing("CZ1","Y1","PLATFORM",10000));
        assertNull(gateway.queryStoredValueClearing("CZ1","WRONG","PLATFORM",10000));
        result.put("unSplitAmount","98.00");
        assertNull(gateway.queryStoredValueClearing("CZ1","Y1","PLATFORM",10000));
    }
    @Test void divideTimeoutRequiresQueryAndQueryChecksRequestIdentity() {
        YeepayApiClient client=mock(YeepayApiClient.class);
        YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");
        YeepayDivideService service=new YeepayDivideService(client,props,new ObjectMapper());
        when(client.post(eq("/rest/v1.0/divide/apply"),anyMap())).thenThrow(new IllegalStateException("timeout"));
        var uncertain=service.apply("M1","PLATFORM","DV1",java.util.List.of(new YeepayDivideService.DivideReceiver("R",1000L,"test")));
        assertTrue(uncertain.accepted());
        assertEquals("PROCESSING",uncertain.status());
        var response=mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code","OPR00000","merchantNo","PLATFORM","orderId","M1","divideRequestId","DV1","status","SUCCESS","divideDetail",java.util.List.of(Map.of("ledgerNo","R","divideDetailNo","D1","amount","10.00","status","SUCCESS"))));
        when(client.get(eq("/rest/v1.0/divide/query"),anyMap())).thenReturn(response);
        assertEquals("D1",service.query("M1","PLATFORM","DV1").details().get(0).divideDetailNo());
        assertNull(service.query("M1","PLATFORM","DV2"));
        assertNull(service.query("M1","OTHER","DV1"));
        verify(client).get(eq("/rest/v1.0/divide/query"),eq(Map.of("parentMerchantNo","PARENT","merchantNo","PLATFORM","orderId","M1","divideRequestId","DV1")));
    }

    @Test void directClearingRequiresOriginalPaidIdentityAndActualRemainingOrderFunds() {
        YeepayApiClient client=mock(YeepayApiClient.class);YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");when(props.getPlatformMerchantNo()).thenReturn("NEW");
        var gateway=new YeepayPaymentGateway(client,props,new ObjectMapper(),"wx-test");
        var response=mock(YopResponse.class);
        var result=new java.util.HashMap<>(Map.of("code","OPR00000","merchantNo","OLD","orderId","M1","uniqueOrderNo","TX","status","SUCCESS","orderAmount","100.00","currencyCode","CNY"));
        result.put("fundProcessType","DELAY_SETTLE");result.put("clearStatus","PROCESSING");result.put("ypSettleAmount","99.00");result.put("unSplitAmount","30.00");
        when(response.getResult()).thenReturn(result);when(client.get(eq("/rest/v1.0/trade/order/query"),anyMap())).thenReturn(response);
        assertNull(gateway.queryDirectOrderClearing("M1","TX","OLD",10000L));
        result.put("clearStatus","SUCCESS");
        assertEquals(3000L,gateway.queryDirectOrderClearing("M1","TX","OLD",10000L));
        verify(client,atLeastOnce()).get(eq("/rest/v1.0/trade/order/query"),argThat(params->"OLD".equals(params.get("merchantNo"))));
        assertNull(gateway.queryDirectOrderClearing("M1","OTHER","OLD",10000L));
        result.put("unSplitAmount","100.00");
        assertNull(gateway.queryDirectOrderClearing("M1","TX","OLD",10000L));
    }

    @Test void divideSynchronousSuccessMustMatchOriginalRequestIdentity() {
        YeepayApiClient client=mock(YeepayApiClient.class);YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");
        var service=new YeepayDivideService(client,props,new ObjectMapper());
        var response=mock(YopResponse.class);
        var result=new java.util.HashMap<String,Object>(Map.of("code","OPR00000","merchantNo","PLATFORM","orderId","M1","status","SUCCESS","divideRequestId","WRONG","divideDetail",java.util.List.of(Map.of("ledgerNo","R","divideDetailNo","D","amount","10.00","status","SUCCESS"))));
        when(response.getResult()).thenReturn(result);when(client.post(eq("/rest/v1.0/divide/apply"),anyMap())).thenReturn(response);
        var receivers=java.util.List.of(new YeepayDivideService.DivideReceiver("R",1000L,"test"));
        assertEquals("PROCESSING",service.apply("M1","PLATFORM","DV1",receivers).status());
        result.put("divideRequestId","DV1");result.put("merchantNo","OTHER");
        assertEquals("PROCESSING",service.apply("M1","PLATFORM","DV1",receivers).status());
        result.put("merchantNo","PLATFORM");
        assertEquals("SUCCESS",service.apply("M1","PLATFORM","DV1",receivers).status());
    }

    @Test void verifiesOrderAndMerchantAndConvertsYuanExactly() {
        YeepayApiClient client=mock(YeepayApiClient.class);
        YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");
        when(props.getPlatformMerchantNo()).thenReturn("PLATFORM");
        YeepayPaymentGateway gateway=new YeepayPaymentGateway(client,props,new ObjectMapper(),"wx-test");
        var response=mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code","OPR00000","merchantNo","PLATFORM","orderId","PR1","uniqueOrderNo","Y1","status","SUCCESS","orderAmount","198.00","currencyCode","CNY"));
        when(client.get(eq("/rest/v1.0/trade/order/query"),anyMap())).thenReturn(response);
        assertEquals(19800L,gateway.queryOrder("PR1").totalAmount());
        assertEquals("Y1",gateway.queryOrder("PR1").transactionId());
        assertNull(gateway.queryOrder("PR2"));
    }

    @Test void closeRequiresConfirmedTerminalStatus() {
        YeepayApiClient client=mock(YeepayApiClient.class);
        YeepayProperties props=mock(YeepayProperties.class);
        when(props.getMerchantNo()).thenReturn("PARENT");when(props.getPlatformMerchantNo()).thenReturn("PLATFORM");
        YeepayPaymentGateway gateway=new YeepayPaymentGateway(client,props,new ObjectMapper(),"wx-test");
        var close=mock(YopResponse.class); when(close.getResult()).thenReturn(Map.of("code","OPR00000","orderId","PR1"));
        var query=mock(YopResponse.class); when(query.getResult()).thenReturn(Map.of("code","OPR00000","merchantNo","PLATFORM","orderId","PR1","status","CLOSE","orderAmount","198.00"));
        when(client.post(eq("/rest/v1.0/trade/order/close"),anyMap())).thenReturn(close);
        when(client.get(eq("/rest/v1.0/trade/order/query"),anyMap())).thenReturn(query);
        assertTrue(gateway.closeOrder("PR1"));
        when(query.getResult()).thenReturn(Map.of("code","OPR00000","merchantNo","PLATFORM","orderId","PR1","status","SUCCESS","orderAmount","198.00"));
        assertFalse(gateway.closeOrder("PR1"));
    }
}
