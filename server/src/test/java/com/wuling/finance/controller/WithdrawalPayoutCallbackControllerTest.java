package com.wuling.finance.controller;

import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.service.WithdrawalService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WithdrawalPayoutCallbackControllerTest {
    private static final String SECRET="test-payout-secret-more-than-32-characters";
    private Map<String,Object> signed(WithdrawalPayoutCallbackController controller,String no,Map<String,Object> body) {
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"payoutSecret",SECRET);
        String path="/internal/withdrawals/"+no+"/payout-result";
        var proof=com.wuling.common.security.InternalFundsSigner.sign(SECRET,path,body);
        var response=controller.payoutResult(no,body,proof.timestamp(),proof.signature());
        assertTrue(com.wuling.common.security.InternalFundsSigner.verifyResponse(SECRET,path,proof.signature(),response));
        return response;
    }
    @Test
    void rejectsDifferentMerchantAndPassesExactAmountForOriginalMerchant() {
        var service = mock(WithdrawalService.class);
        var controller = new WithdrawalPayoutCallbackController(service);
        var withdrawal = new Withdrawal();
        withdrawal.setPayeeSnapshot("{\"yeepayMerchantNo\":\"ORIGINAL\"}");
        when(service.findByNo("WD1")).thenReturn(withdrawal);
        assertEquals(false, signed(controller,"WD1", Map.of("success", true, "channel", "YEEPAY",
                "merchantNo", "OTHER", "amountFen", 500L)).get("ok"));
        verify(service, never()).confirmPaid(anyString(), anyString(), any(),any(),any(),any());
        when(service.confirmPaid("WD1","YEEPAY",500L,495L,5L,"YS1")).thenReturn(true);
        assertEquals(true, signed(controller,"WD1", Map.of("success", true, "channel", "YEEPAY",
                "merchantNo", "ORIGINAL", "amountFen", 500L,"actualReceivedFen",495L,"feeFen",5L,"providerSettlementNo","YS1")).get("ok"));
        verify(service).confirmPaid("WD1", "YEEPAY", 500L,495L,5L,"YS1");
    }

    @Test void failureWithoutValidReceiptIsNotAcknowledged() {
        var service=mock(WithdrawalService.class);
        var controller=new WithdrawalPayoutCallbackController(service);
        var withdrawal=new Withdrawal();
        withdrawal.setPayeeSnapshot("{\"wxMerchantNo\":\"M\",\"wxAppId\":\"APP\",\"wxOpenidFingerprint\":\"F\"}");
        when(service.findByNo("WD1")).thenReturn(withdrawal);
        assertEquals(false,signed(controller,"WD1",Map.of("success",false,"channel","WXPAY","merchantNo","M","wxAppId","APP","wxOpenidFingerprint","F")).get("ok"));
        verify(service).confirmFailed(eq("WD1"),anyString(),eq("WXPAY"),isNull(),isNull(),isNull(),isNull());
    }

    @Test void changedYeepayParentCannotConfirmFrozenPayout() {
        var service=mock(WithdrawalService.class);
        var controller=new WithdrawalPayoutCallbackController(service);
        var withdrawal=new Withdrawal();withdrawal.setPayeeSnapshot("{\"yeepayMerchantNo\":\"SUB\",\"yeepayParentMerchantNo\":\"OLD\"}");
        when(service.findByNo("WD1")).thenReturn(withdrawal);
        assertEquals(false,signed(controller,"WD1",Map.of("success",true,"channel","YEEPAY","merchantNo","SUB","yeepayParentMerchantNo","NEW","amountFen",500L)).get("ok"));
        verify(service,never()).confirmPaid(anyString(),anyString(),any(),any(),any(),any());
    }

    @Test void differentWxRecipientInSignedResultStillCannotConfirm() {
        var service=mock(WithdrawalService.class);
        var controller=new WithdrawalPayoutCallbackController(service);
        var withdrawal=new Withdrawal();withdrawal.setPayeeSnapshot("{\"wxMerchantNo\":\"M\",\"wxAppId\":\"APP\",\"wxOpenidFingerprint\":\"F\"}");
        when(service.findByNo("WD1")).thenReturn(withdrawal);
        assertEquals(false,signed(controller,"WD1",Map.of("success",true,"channel","WXPAY","merchantNo","M","wxAppId","APP","wxOpenidFingerprint","OTHER","amountFen",500L)).get("ok"));
        verify(service,never()).confirmPaid(anyString(),anyString(),any(),any(),any(),any());
    }

    @Test void unauthenticatedOrChangedWithdrawalResultNeverCallsLedgerService() {
        var service=mock(WithdrawalService.class);
        var controller=new WithdrawalPayoutCallbackController(service);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"payoutSecret",SECRET);
        Map<String,Object> body=Map.of("success",true,"channel","WXPAY","amountFen",500L,"merchantNo","M");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->controller.payoutResult("WD1",body,null,null));
        var proof=com.wuling.common.security.InternalFundsSigner.sign(SECRET,"/internal/withdrawals/WD1/payout-result",body);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->controller.payoutResult("WD2",body,proof.timestamp(),proof.signature()));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->controller.payoutResult("WD1",Map.of("success",false,"channel","WXPAY","amountFen",500L,"merchantNo","M"),proof.timestamp(),proof.signature()));
        verifyNoInteractions(service);
    }
}
