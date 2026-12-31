package com.wuling.finance.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.entity.SubjectAccount;
import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.mapper.SubjectAccountMapper;
import com.wuling.finance.mapper.WithdrawalMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PromotionChannelBalanceServiceTest {
    private final SettlementRecordMapper records = mock(SettlementRecordMapper.class);
    private final WithdrawalMapper withdrawals = mock(WithdrawalMapper.class);
    private final SubjectAccountMapper accounts = mock(SubjectAccountMapper.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PromotionDividendFundingService dividends = mock(PromotionDividendFundingService.class);
    private final StoredValueSettlementFundingService storedValue = mock(StoredValueSettlementFundingService.class);
    private ChannelBalanceService service;

    @BeforeEach void setup() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "fund-test");
        assistant.setCurrentNamespace("fund-test");
        TableInfoHelper.initTableInfo(assistant, SettlementRecord.class);
        TableInfoHelper.initTableInfo(assistant, SubjectAccount.class);
        TableInfoHelper.initTableInfo(assistant, Withdrawal.class);
        service = new ChannelBalanceService(records, withdrawals, accounts);
        service.setPromotionJdbc(jdbc);
        service.setDividendFunding(dividends);
        service.setStoredValueFunding(storedValue);
        SubjectAccount account = new SubjectAccount();
        account.setAvailableBalance(100000L);
        when(accounts.selectOne(any())).thenReturn(account);
        when(accounts.selectBySubjectIdForUpdate(1L)).thenReturn(account);
        when(withdrawals.selectList(any())).thenReturn(List.of());
    }

    @SuppressWarnings("unchecked")
    @Test void wxUsesOnlyExplicitWxOrdersAndLatestWxDividend() {
        SettlementRecord order = new SettlementRecord();
        order.setAmount(1000L);
        order.setRefundedAmount(500L);
        Withdrawal held = new Withdrawal();
        held.setAmount(300L);
        when(records.selectList(any())).thenReturn(List.of(order));
        when(withdrawals.selectList(any())).thenReturn(List.of(held));
        when(jdbc.queryForObject(contains("a.wx_amount"), eq(Long.class), eq(1L))).thenReturn(200L);
        assertEquals(900L, service.promotionWithdrawable(1L, "WXPAY"));
        ArgumentCaptor<LambdaQueryWrapper<SettlementRecord>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(records).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("fund_channel"));
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue("WXPAY"));
        assertFalse(sql.contains("divide_status"));
    }

    @SuppressWarnings("unchecked")
    @Test void yeepayLimitsToActuallyDividedNetAndNoUntransferredDividend() {
        SettlementRecord order = new SettlementRecord();
        order.setAmount(700L);
        order.setDividedAmount(1000L);
        order.setRefundedAmount(300L);
        SettlementRecord partial = new SettlementRecord();
        partial.setAmount(500L);
        partial.setDividedAmount(200L);
        SettlementRecord unverified = new SettlementRecord();
        unverified.setAmount(1500L);
        when(records.selectList(any())).thenReturn(List.of(order, partial, unverified));
        assertEquals(900L, service.promotionWithdrawable(1L, "YEEPAY"));
        verify(jdbc, never()).queryForObject(contains("a.wx_amount"), eq(Long.class), eq(1L));
        ArgumentCaptor<LambdaQueryWrapper<SettlementRecord>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(records).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("fund_channel"));
        assertTrue(sql.contains("divide_status"));
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue("YEEPAY"));
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(SettlementRecord.DIVIDE_SUCCESS));
    }

    @Test void unresolvedRefundBlocksNewAndAlreadyReservedWithdrawal() {
        when(jdbc.queryForObject(contains("promotion_refund_posting"), eq(Long.class), eq(1L), eq(1L), eq(1L))).thenReturn(1L);
        assertEquals(0L, service.promotionWithdrawable(1L, "WXPAY"));
        assertFalse(service.promotionWithdrawalCovered(1L, "YEEPAY"));
        verifyNoInteractions(records, withdrawals);
    }

    @Test void unresolvedOrdinaryOrderRefundAlsoBlocksBothChannels() {
        when(jdbc.queryForObject(contains("fund_order_refund_target"),eq(Long.class),eq(1L))).thenReturn(1L);
        assertEquals(0L,service.wxpayWithdrawable(1L));
        assertEquals(0L,service.yeepayWithdrawable(1L));
        assertFalse(service.withdrawalCovered(1L,"YEEPAY"));
        verifyNoInteractions(records,withdrawals);
    }

    @Test void contradictoryTerminalEvidenceBlocksFutureWithdrawals() {
        when(jdbc.queryForObject(contains("withdrawal_payout_conflict"),eq(Long.class),eq(1L))).thenReturn(1L);
        assertEquals(0L,service.promotionWithdrawable(1L,"WXPAY"));
        assertFalse(service.promotionWithdrawalCovered(1L,"YEEPAY"));
        verifyNoInteractions(records,withdrawals);
    }

    @Test void disputedStoredPaymentBlocksItsSettlementAndDividendRecipients() {
        when(jdbc.queryForObject(contains("balance_pay_intent"),eq(Long.class),eq(1L),eq(1L))).thenReturn(1L);
        assertEquals(0L,service.promotionWithdrawable(1L,"WXPAY"));
        assertFalse(service.withdrawalCovered(1L,"YEEPAY"));
        verifyNoInteractions(records,withdrawals);
    }

    @Test void originalYeepayDivideProofCannotAloneReleaseUnverifiedPaymentSource() {
        var config=mock(com.wuling.finance.yeepay.YeepayConfigReader.class);
        var onboard=mock(com.wuling.subject.onboard.MerchantOnboardService.class);
        when(config.platformMerchantNo()).thenReturn("PAYER");
        when(onboard.isOnboarded(1L)).thenReturn(true);
        when(onboard.yeepayMerchantNo(1L)).thenReturn("RECEIVER");
        service.setMerchantIdentity(config,onboard);
        var record=new SettlementRecord();record.setAmount(500L);record.setDividedAmount(500L);record.setOrderNo("O1");record.setFundChannel("YEEPAY");
        record.setDivideMerchantNo("PAYER");record.setDivideReceiverNo("RECEIVER");record.setYeepayDivideDetailNo("DETAIL");
        when(records.selectList(any())).thenReturn(List.of(record));
        when(jdbc.queryForObject(contains("sum(case when channel=?"),eq(Long.class),eq("YEEPAY"),eq("PAYER"),eq("O1"))).thenReturn(0L,1L);
        assertEquals(0L,service.promotionWithdrawable(1L,"YEEPAY"));
        assertEquals(500L,service.promotionWithdrawable(1L,"YEEPAY"));
    }

    @Test void approvalIncludesReservedWithdrawalAndRejectsShortfall() {
        SettlementRecord order = new SettlementRecord();
        order.setAmount(500L);
        Withdrawal held = new Withdrawal();
        held.setAmount(500L);
        when(records.selectList(any())).thenReturn(List.of(order));
        when(withdrawals.selectList(any())).thenReturn(List.of(held));
        assertEquals(0L, service.promotionWithdrawable(1L, "WXPAY"));
        assertTrue(service.promotionWithdrawalCovered(1L, "WXPAY"));
        order.setAmount(499L);
        assertFalse(service.promotionWithdrawalCovered(1L, "WXPAY"));
    }

    @Test void confirmedDividendAndStoredValueFundsReleaseOnlyToTheirOwnChannel() {
        when(records.selectList(any())).thenReturn(List.of());
        when(dividends.confirmedForSubject(1L)).thenReturn(200L);
        when(storedValue.confirmedNet(1L, "YEEPAY")).thenReturn(400L);
        when(storedValue.confirmedNet(1L, "WXPAY")).thenReturn(100L);
        Withdrawal occupied = new Withdrawal();
        occupied.setAmount(50L);
        when(withdrawals.selectList(any())).thenReturn(List.of(occupied));
        assertEquals(550L, service.promotionWithdrawable(1L, "YEEPAY"));
        assertEquals(50L, service.promotionWithdrawable(1L, "WXPAY"));
    }

    @Test void legacyRoleWxResidualExcludesUnconfirmedStoredValueAndYeepayEntitlement() {
        SubjectAccount account = new SubjectAccount();
        account.setAvailableBalance(1000L);
        when(accounts.selectOne(any())).thenReturn(account);
        when(records.selectList(any())).thenReturn(List.of());
        when(storedValue.confirmedNet(1L, "YEEPAY")).thenReturn(300L);
        when(storedValue.unconfirmedNet(1L)).thenReturn(400L);
        assertEquals(300L, service.yeepayWithdrawable(1L));
        assertEquals(300L, service.wxpayWithdrawable(1L));
        account.setAvailableBalance(699L);
        assertFalse(service.withdrawalCovered(1L, "WXPAY"));
    }

    @Test void unknownRealChannelIsNotTreatedAsWx() {
        assertEquals(0L, service.promotionWithdrawable(1L, "STORED_VALUE"));
        verifyNoInteractions(records, withdrawals, jdbc);
    }

    @Test void historicalRefundConflictHoldsBothChannelBalances() {
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("refund_dispatch_history"),eq(Long.class),eq(1L),eq(1L),eq(1L))).thenReturn(1L);
        assertTrue(service.hasFundingHold(1L));
        assertEquals(0L,service.promotionWithdrawable(1L,"WXPAY"));
        assertEquals(0L,service.promotionWithdrawable(1L,"YEEPAY"));
    }

    @Test void directDivideReviewHoldsBothChannelBalances() {
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("r.divide_status='REVIEW'"),eq(Long.class),eq(1L),eq(1L))).thenReturn(1L);
        assertTrue(service.hasFundingHold(1L));
        assertEquals(0L,service.promotionWithdrawable(1L,"WXPAY"));
        assertEquals(0L,service.promotionWithdrawable(1L,"YEEPAY"));
    }

    @Test void locksPromotionCashAccountBeforeWithdrawalGate() {
        service.lockPromotionAccount(1L);
        verify(accounts).selectBySubjectIdForUpdate(1L);
        assertThrows(com.wuling.common.exception.BusinessException.class, () -> service.lockPromotionAccount(2L));
    }
}
