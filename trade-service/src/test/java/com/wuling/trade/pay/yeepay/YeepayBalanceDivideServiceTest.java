package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class YeepayBalanceDivideServiceTest {
    private final YeepayApiClient api = mock(YeepayApiClient.class);
    private final YeepayProperties properties = mock(YeepayProperties.class);
    private final ObjectMapper json = new ObjectMapper();
    private YeepayBalanceDivideService service;

    @BeforeEach void setup() {
        when(properties.getPlatformMerchantNo()).thenReturn("PLATFORM");
        service = new YeepayBalanceDivideService(api, properties, json, true);
        service.setBalanceDivideMaxFeeFen(0L);
    }

    @Test void signedApplyAndQueryUseBalanceProductAndCheckActualCreditedAmount() throws Exception {
        var request = new YeepayBalanceDivideService.Request("DV1", "PLATFORM", "PLATFORM", "RECEIVER", 123, null, null, null);
        var response = response(Map.of("code", "SR000000", "data", Map.of("parentMerchantNo", "PLATFORM", "merchantNo", "PLATFORM",
                "divideRequestId", "DV1", "divideDetail", json.writeValueAsString(List.of(Map.of(
                        "receiverNo", "RECEIVER", "receiverType", "MERCHANT", "divideAmount", "1.23", "receiveAmount", "1.23", "status", "SUCCESS", "detailNo", "D1"))))));
        when(api.post(eq("/rest/v1.0/divide/balance/apply"), anyMap())).thenReturn(response);
        assertEquals("SUCCESS", service.apply(request).status());
        verify(api).post(eq("/rest/v1.0/divide/balance/apply"), argThat(m -> "PLATFORM".equals(m.get("parentMerchantNo"))
                && "PLATFORM".equals(m.get("merchantNo")) && "YEEPAY_ACCOUNT".equals(m.get("accountType"))
                && m.get("divideDetail").contains("\"divideAmount\":\"1.23\"") && m.get("divideDetail").contains("\"ledgerType\":\"MERCHANT\"")));
        when(api.get(eq("/rest/v1.0/divide/balance/query"), anyMap())).thenReturn(response);
        assertEquals("D1", service.query(request).detailNo());
        verify(api).get("/rest/v1.0/divide/balance/query", Map.of("merchantNo", "PLATFORM", "divideRequestId", "DV1"));
        var wrong = new YeepayBalanceDivideService.Request("DV1", "PLATFORM", "PLATFORM", "OTHER", 123, null, null, null);
        assertEquals("PROCESSING", service.query(wrong).status());
        var underpaid = response(Map.of("code", "SR000000", "data", Map.of("parentMerchantNo", "PLATFORM", "merchantNo", "PLATFORM",
                "divideRequestId", "DV1", "accountType", "YEEPAY_ACCOUNT", "status", "SUCCESS", "divideDetail", List.of(Map.of(
                        "receiverNo", "RECEIVER", "receiverType", "MERCHANT", "divideAmount", "1.23", "receiveAmount", "1.22", "status", "SUCCESS", "detailNo", "D1")))));
        when(api.get(eq("/rest/v1.0/divide/balance/query"), anyMap())).thenReturn(underpaid);
        assertEquals("PROCESSING", service.query(request).status());
        var absent=response(Map.of("code", "SR000006"));
        when(api.get(eq("/rest/v1.0/divide/balance/query"), anyMap())).thenReturn(absent);
        assertEquals("NOT_FOUND", service.query(request).status());
    }

    @Test void disabledNewTransfersCanStillQueryAndReturnOriginalFunds() throws Exception {
        service = new YeepayBalanceDivideService(api, properties, json, false);
        var pay = new YeepayBalanceDivideService.Request("DV1", "PLATFORM", "PLATFORM", "RECEIVER", 123, null, null, null);
        assertFalse(service.available());
        assertEquals("UNAVAILABLE", service.apply(pay).status());
        verifyNoInteractions(api);
        var back = new YeepayBalanceDivideService.Request("DV2", "PLATFORM", "PLATFORM", "RECEIVER", 23, "DV1", "DV1", "D1");
        var response = response(Map.of("code", "SR000000", "data", Map.of("merchantNo", "PLATFORM", "divideRequestId", "DV1", "divideBackRequestId", "DV2", "accountType", "YEEPAY_ACCOUNT", "status", "SUCCESS",
                "divideBackDetail", List.of(Map.of("detailNo", "D1", "detailBackNo", "BACK1", "receiverNo", "RECEIVER", "amount", "0.23", "status", "SUCCESS", "returnDebitAmount", "0.23", "returnReceiveAmount", "0.23")))));
        when(api.postJson(eq("/rest/v1.0/divide/back/apply"), anyString())).thenReturn(response);
        assertEquals("BACK1", service.apply(back).detailNo());
        verify(api).postJson(eq("/rest/v1.0/divide/back/apply"), argThat(v -> v.contains("DV1") && v.contains("DV2") && v.contains("D1") && v.contains("0.23")));
        when(api.postJson(eq("/rest/v1.0/divide/balance/back-query"), anyString())).thenReturn(response);
        assertEquals("SUCCESS", service.query(back).status());
        when(api.postJson(eq("/rest/v1.0/divide/balance/back-query"), anyString())).thenThrow(new IllegalStateException("timeout"));
        assertEquals("PROCESSING", service.query(back).status());
    }

    @Test void derivesMissingEvidenceFromTwoVerifiedAmounts() throws Exception {
        var request=new YeepayBalanceDivideService.Request("DV1","PLATFORM","PLATFORM","RECEIVER",123,null,null,null);
        var detail=new java.util.HashMap<String,Object>(Map.of("receiverNo","RECEIVER","receiverType","MERCHANT",
                "divideAmount","1.23","debitAmount","1.26","feeAmount","0.03","status","SUCCESS","detailNo","D1"));
        var response=response(Map.of("code","SR000000","data",Map.of("parentMerchantNo","PLATFORM","merchantNo","PLATFORM",
                "divideRequestId","DV1","divideDetail",List.of(detail))));
        when(api.get(eq("/rest/v1.0/divide/balance/query"),anyMap())).thenReturn(response);
        var result=service.query(request);
        assertEquals("SUCCESS",result.status());
        assertEquals(123L,result.creditFen());
        detail.remove("feeAmount");
        detail.put("receiveAmount","1.23");
        assertEquals(3L,service.query(request).feeFen());
        detail.remove("debitAmount");
        detail.put("feeAmount","0.03");
        assertEquals(126L,service.query(request).debitFen());
        detail.put("debitAmount","1.27");
        assertEquals("PROCESSING",service.query(request).status());
    }

    @Test void incompleteOrConflictingReturnReferenceMustNeverBecomeANewPay() {
        var missingOrigin=new YeepayBalanceDivideService.Request("DV2","PLATFORM","PLATFORM","RECEIVER",23,null,"DV1","D1");
        var reusedOrigin=new YeepayBalanceDivideService.Request("DV1","PLATFORM","PLATFORM","RECEIVER",23,"DV1","DV1","D1");
        assertEquals("UNAVAILABLE",service.apply(missingOrigin).status());
        assertEquals("UNAVAILABLE",service.apply(reusedOrigin).status());
        assertEquals("PROCESSING",service.query(missingOrigin).status());
        verifyNoInteractions(api);
    }

    @Test void missingVerifiedFeeLimitBlocksOnlyNewPay() throws Exception {
        service.setBalanceDivideMaxFeeFen(-1L);
        var pay=new YeepayBalanceDivideService.Request("DV1","PLATFORM","PLATFORM","RECEIVER",123,null,null,null);
        assertFalse(service.available());
        assertEquals("UNAVAILABLE",service.apply(pay).status());
        verifyNoInteractions(api);
        var absent=response(Map.of("code","SR000006"));
        when(api.get(eq("/rest/v1.0/divide/balance/query"),anyMap())).thenReturn(absent);
        assertEquals("NOT_FOUND",service.query(pay).status());
    }

    @Test void failedTransferFeeRequiresActualDebitAndUniqueChannelProof() {
        var req=new YeepayBalanceDivideService.Request("DV1","PLATFORM","PLATFORM","RECEIVER",123,null,null,null);
        var detail=new java.util.HashMap<String,Object>(Map.of("receiverNo","RECEIVER","receiverType","MERCHANT","divideAmount","1.23",
                "receiveAmount","0.00","debitAmount","0.03","feeAmount","0.03","status","FAIL","detailNo","D1"));
        var failure=response(Map.of("code","SR000000","data",Map.of("parentMerchantNo","PLATFORM","merchantNo","PLATFORM",
                "divideRequestId","DV1","status","FAIL","divideDetail",List.of(detail))));
        when(api.get(eq("/rest/v1.0/divide/balance/query"),anyMap())).thenReturn(failure);
        var result=service.query(req);
        assertEquals("FAIL",result.status());
        assertEquals(3L,result.feeFen());
        detail.remove("debitAmount");
        assertEquals("FAIL",service.query(req).status());
        assertNull(service.query(req).feeFen());
        detail.put("receiveAmount","0.01");
        assertEquals("PROCESSING",service.query(req).status());
    }

    private YopResponse response(Object result) {
        YopResponse response = mock(YopResponse.class);
        when(response.getResult()).thenReturn(result);
        return response;
    }
}
