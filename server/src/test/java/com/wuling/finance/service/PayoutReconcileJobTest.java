package com.wuling.finance.service;

import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.port.PayoutPort;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.time.LocalDateTime;
import static org.mockito.Mockito.*;

class PayoutReconcileJobTest {
    @Test
    void firstDispatchChecksCurrentFundingAndNeverSubmitsFailedGate() {
        var tasks=mock(WithdrawalDispatchTaskService.class);
        var port=mock(PayoutPort.class);
        var withdrawals=mock(WithdrawalService.class);
        var withdrawal=new Withdrawal();
        withdrawal.setId(1L);withdrawal.setWithdrawNo("WD1");withdrawal.setSubjectId(1L);withdrawal.setPayoutChannel("YEEPAY");
        var claim=new WithdrawalDispatchTaskService.Claim(withdrawal,"lease",true,"YEEPAY","ORIGINAL",1,LocalDateTime.now());
        when(tasks.due()).thenReturn(List.of(1L));
        when(tasks.claim(1L)).thenReturn(claim);
        when(withdrawals.verifyFirstDispatch(claim)).thenThrow(new com.wuling.common.exception.BusinessException(com.wuling.common.api.ResultCode.BAD_REQUEST,"退款待冲正"));
        new PayoutReconcileJob(tasks,port,withdrawals).reconcileProcessing();
        verify(withdrawals).confirmNotSubmitted(claim,"退款待冲正");
        verifyNoInteractions(port);
    }

    @Test
    void recoveredLeaseQueriesStoredMerchantAndNeverResubmits() {
        var tasks = mock(WithdrawalDispatchTaskService.class);
        var port = mock(PayoutPort.class);
        var withdrawals = mock(WithdrawalService.class);
        var withdrawal = new Withdrawal();
        withdrawal.setId(1L);
        withdrawal.setWithdrawNo("WD1");
        withdrawal.setSubjectId(1L);
        withdrawal.setPayoutChannel("YEEPAY");
        var claim = new WithdrawalDispatchTaskService.Claim(withdrawal,"lease",false,"YEEPAY","ORIGINAL",2,LocalDateTime.now());
        when(tasks.due()).thenReturn(List.of(1L));
        when(tasks.claim(1L)).thenReturn(claim);
        when(port.query("WD1", "ORIGINAL", "YEEPAY"))
                .thenReturn(new PayoutPort.PayoutQueryResult(true, "SUCCESS", null, 500L,495L,5L,"SETTLE"));
        new PayoutReconcileJob(tasks, port, withdrawals).reconcileProcessing();
        verify(withdrawals).confirmPaid("WD1", "YEEPAY", 500L,495L,5L,"SETTLE");
        verify(port,never()).transfer(anyString(),anyLong(),any(),anyString());
    }
}
