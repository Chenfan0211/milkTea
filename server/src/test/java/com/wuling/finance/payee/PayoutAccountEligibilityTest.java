package com.wuling.finance.payee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.finance.mapper.PayoutAccountMapper;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PayoutAccountEligibilityTest {
    @Test void pendingDefaultCardCannotSilentlySwitchToAnotherReceiver() {
        var mapper=mock(PayoutAccountMapper.class);
        var service=new PayoutAccountService(mapper,mock(MerchantOnboardService.class),mock(YeepaySettleCardPort.class),new ObjectMapper());
        var pending=new PayoutAccount();pending.setId(1L);pending.setStatus("ACTIVE");pending.setIsDefault(1);pending.setVerifyStatus("PENDING");
        when(mapper.selectOne(any())).thenReturn(pending);
        assertNull(service.defaultAccountId(1L));
        verify(mapper,times(1)).selectOne(any());
    }

    @Test void passedButMissingProviderCardProofCannotBeDefaultPayoutRecipient() {
        var mapper=mock(PayoutAccountMapper.class);
        var service=new PayoutAccountService(mapper,mock(MerchantOnboardService.class),mock(YeepaySettleCardPort.class),new ObjectMapper());
        var incomplete=new PayoutAccount();incomplete.setId(1L);incomplete.setVerifyStatus("PASS");incomplete.setStatus("ACTIVE");
        when(mapper.selectOne(any())).thenReturn(null,incomplete);
        assertNull(service.defaultAccountId(1L));
    }
}
