package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import com.wuling.trade.pay.payout.PayoutGateway;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class YeepayPayoutGatewayTest {
    private final YeepayApiClient client = mock(YeepayApiClient.class);
    private final YeepayProperties properties = new YeepayProperties();
    private final YeepaySettleService service = new YeepaySettleService(client, properties, new ObjectMapper());
    private final YeepayPayoutGateway gateway = new YeepayPayoutGateway(service);

    private PayoutGateway.PayeeRef verifiedPayee() {
        String secret = "test-secret-with-at-least-thirty-two-characters";
        org.springframework.test.util.ReflectionTestUtils.setField(service,"payoutProofSecret",secret);
        var result = mock(YopResponse.class);
        when(result.getResult()).thenReturn(Map.of("code","000000","merchantNo","SUB","parentMerchantNo","PARENT",
                "merchantSettleWayQueryDtos",List.of(Map.of("settleRatio","100","bankCardNo","1234567890123456","accountName","NAME"))));
        when(client.get(eq("/rest/v1.0/settle/settle-way/query"),anyMap())).thenReturn(result);
        return new PayoutGateway.PayeeRef(1L,"YEEPAY",null,"SUB","CARD",com.wuling.common.security.PayoutCardFingerprint.of("1234567890123456",secret),"NAME",null,"PARENT");
    }

    @Test
    void unsupportedExactAmountProductDoesNotSendAllBalanceSettlement() {
        var result = gateway.transfer("WD1", 500L,
                PayoutGateway.PayeeRef.ofYeepay(1L, "SUB", "CARD"), "提现");
        assertFalse(result.accepted());
        verifyNoInteractions(client);
    }

    @Test
    void signedAmountProductSendsExactYuanNeverAll() {
        properties.setMerchantNo("PARENT");
        properties.setAmountSettlementEnabled(true);
        var response = mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code", "000000", "merchantNo", "SUB",
                "settleRequestNo", "WD1", "yeepayFlowNo", "YP1"));
        when(client.post(eq("/rest/v1.0/settle/self-settle/apply"), anyMap())).thenReturn(response);
        var result = gateway.transfer("WD1", 501L,
                verifiedPayee(), "提现");
        assertTrue(result.accepted());
        assertEquals("YP1", result.batchNo());
        verify(client).post(eq("/rest/v1.0/settle/self-settle/apply"), argThat(params ->
                "AMOUNT".equals(params.get("operatePeriod")) && "5.01".equals(params.get("settleAmount"))
                        && "WD1".equals(params.get("settleRequestNo")) && "SUB".equals(params.get("merchantNo"))));
    }

    @Test
    void unknownSubmitOutcomeRetainsFrozenBalanceForQuery() {
        properties.setMerchantNo("PARENT");
        properties.setAmountSettlementEnabled(true);
        when(client.post(eq("/rest/v1.0/settle/self-settle/apply"), anyMap()))
                .thenThrow(new IllegalStateException("timeout"));
        var result = gateway.transfer("WD1", 500L,
                verifiedPayee(), "提现");
        assertTrue(result.accepted());
        assertNull(result.batchNo());
        verify(client, times(1)).post(anyString(), anyMap());
    }

    @Test
    void queryUsesDocumentedRecordsAndVerifiedGrossAmount() {
        properties.setMerchantNo("PARENT");
        var response = mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code", "000000", "merchantNo", "SUB",
                "settleRecordQueryDtos", List.of(Map.of("summaryNo", "YS1", "status", "SUCCESS",
                        "settleAmount", "5.01", "realAmount", "5.00", "realFee", "0.01",
                        "settleRecordDetailsDtos", List.of(Map.of("status", "REMIT_SUCCESS", "correct", false,
                                "accountType", "DEBIT_CARD", "realAmount", "5.00"))))));
        when(client.get(eq("/rest/v1.0/settle/records/query"), anyMap())).thenReturn(response);
        var result = gateway.query("WD1", "SUB");
        assertEquals("SUCCESS", result.status());
        assertEquals(501L, result.amountFen());
        assertEquals(500L,result.actualReceivedFen());
        assertEquals(1L,result.feeFen());
        assertEquals("YS1",result.providerSettlementNo());
        assertNull(gateway.query("WD1", "OTHER"));
        assertNull(gateway.query("WD1","SUB","OTHER-PARENT"));
    }

    @Test
    void partialSuccessCannotBeTreatedAsFailedOrFullyPaid() {
        properties.setMerchantNo("PARENT");
        var response = mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code", "000000", "merchantNo", "SUB",
                "settleRecordQueryDtos", List.of(Map.of("summaryNo", "YS1", "status", "SETTLE_FAIL",
                        "settleAmount", "10.00", "realAmount", "5.00", "realFee", "0.00",
                        "settleRecordDetailsDtos", List.of(Map.of("status", "REMIT_SUCCESS", "correct", false),
                                Map.of("status", "REMIT_FAIL", "correct", false))))));
        when(client.get(eq("/rest/v1.0/settle/records/query"), anyMap())).thenReturn(response);
        assertNull(gateway.query("WD1", "SUB"));
    }

    @Test
    void definitiveZeroPayFailureIsReturnedAsFailure() {
        properties.setMerchantNo("PARENT");
        var response = mock(YopResponse.class);
        when(response.getResult()).thenReturn(Map.of("code", "000000", "merchantNo", "SUB",
                "settleRecordQueryDtos", List.of(Map.of("summaryNo", "YS1", "status", "SETTLE_FAIL",
                        "settleAmount", "10.00", "realAmount", "0.00", "realFee", "0.00",
                        "settleRecordDetailsDtos", List.of(Map.of("status", "REMIT_FAIL", "correct", false))))));
        when(client.get(eq("/rest/v1.0/settle/records/query"), anyMap())).thenReturn(response);
        var result=gateway.query("WD1", "SUB");
        assertEquals("SETTLE_FAIL",result.status());
        assertEquals(1000L,result.amountFen());
        assertEquals(0L,result.actualReceivedFen());
        assertEquals(0L,result.feeFen());
    }

    @Test void failureCannotBeProvenByEmptyDetailsOrNonzeroFee() {
        properties.setMerchantNo("PARENT");
        var response=mock(YopResponse.class);
        when(client.get(eq("/rest/v1.0/settle/records/query"),anyMap())).thenReturn(response);
        when(response.getResult()).thenReturn(Map.of("code","000000","merchantNo","SUB","settleRecordQueryDtos",List.of(Map.of("summaryNo","YS1","status","SETTLE_FAIL","settleAmount","10.00","realAmount","0.00","realFee","0.10","settleRecordDetailsDtos",List.of(Map.of("status","REMIT_FAIL"))))));
        assertNull(gateway.query("WD1","SUB"));
        when(response.getResult()).thenReturn(Map.of("code","000000","merchantNo","SUB","settleRecordQueryDtos",List.of(Map.of("summaryNo","YS1","status","SETTLE_FAIL","settleAmount","10.00","realAmount","0.00","realFee","0.00","settleRecordDetailsDtos",List.of()))));
        assertNull(gateway.query("WD1","SUB"));
    }
}
