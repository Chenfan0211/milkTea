package com.wuling.finance;

import com.wuling.finance.entity.FundFlow;
import com.wuling.finance.entity.ReconcileIssue;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.entity.SplitRule;
import com.wuling.finance.entity.SplitSnapshot;
import com.wuling.finance.entity.SubjectAccount;
import com.wuling.finance.mapper.FundFlowMapper;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.mapper.SplitRuleMapper;
import com.wuling.finance.mapper.SplitSnapshotMapper;
import com.wuling.finance.mapper.SubjectAccountMapper;
import com.wuling.finance.service.LedgerService;
import com.wuling.finance.service.ReconcileService;
import com.wuling.finance.service.SplitCalculator;
import com.wuling.subject.port.SubjectQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 统一记账、核销即结算与退款冲正的行为测试。
 *
 * <p>测试只 mock 数据库 Mapper、主体端口和事务管理器，账务计算与 LedgerService
 * 业务逻辑使用真实对象，避免把断言变成对 mock 自身行为的验证。
 */
class LedgerServiceTest {

    private SplitRuleMapper splitRuleMapper;
    private SplitSnapshotMapper splitSnapshotMapper;
    private SubjectAccountMapper subjectAccountMapper;
    private FundFlowMapper fundFlowMapper;
    private SettlementRecordMapper settlementRecordMapper;
    private ReconcileService reconcileService;
    private SubjectQueryPort subjectQueryPort;
    private com.wuling.finance.mapper.DepositRecordMapper depositRecordMapper;
    private PlatformTransactionManager transactionManager;
    private LedgerService ledgerService;

    @BeforeEach
    void setUp() {
        splitRuleMapper = mock(SplitRuleMapper.class);
        splitSnapshotMapper = mock(SplitSnapshotMapper.class);
        subjectAccountMapper = mock(SubjectAccountMapper.class);
        fundFlowMapper = mock(FundFlowMapper.class);
        settlementRecordMapper = mock(SettlementRecordMapper.class);
        reconcileService = mock(ReconcileService.class);
        subjectQueryPort = mock(SubjectQueryPort.class);
        depositRecordMapper = mock(com.wuling.finance.mapper.DepositRecordMapper.class);
        transactionManager = mock(PlatformTransactionManager.class);

        when(transactionManager.getTransaction(any()))
                .thenReturn(new SimpleTransactionStatus());
        when(subjectAccountMapper.updateById(any(SubjectAccount.class))).thenReturn(1);
        when(settlementRecordMapper.updateById(any(SettlementRecord.class))).thenReturn(1);
        when(settlementRecordMapper.updateStatusIfCurrent(anyLong(), any(), any())).thenReturn(1);
        when(settlementRecordMapper.deductAmountIfCurrent(anyLong(), any(), anyLong(), anyLong())).thenReturn(1);
        when(fundFlowMapper.insert(any(FundFlow.class))).thenReturn(1);

        ledgerService = new LedgerService(
                splitRuleMapper,
                splitSnapshotMapper,
                subjectAccountMapper,
                fundFlowMapper,
                settlementRecordMapper,
                reconcileService,
                subjectQueryPort,
                new SplitCalculator(),
                transactionManager,
                depositRecordMapper,
                new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                        .getBeanProvider(com.wuling.finance.divide.DivideRefundService.class));
    }

    @Test
    void postIncomeUpdatesAvailableBalanceAndWritesCompleteSnapshot() {
        SubjectAccount account = account(10L, 100L, "STORE", 500L, 0L);
        stubSingleAccount(account);

        FundFlow flow = ledgerService.post(new LedgerService.Posting(
                100L,
                "STORE",
                "INCOME",
                250L,
                LedgerService.BUCKET_AVAILABLE,
                88L,
                "ORDER-88",
                99L,
                "ORDER",
                "ORDER-88",
                LedgerService.SETTLE_SETTLED,
                "订单核销分账入账"));

        assertEquals(750L, account.getAvailableBalance());
        assertEquals(0L, account.getFrozenBalance());
        assertEquals(250L, flow.getAmount());
        assertEquals(250L, flow.getChangeAmount());
        assertEquals("INCOME", flow.getType());
        assertEquals("in", flow.getDirection());
        assertEquals(LedgerService.BUCKET_AVAILABLE, flow.getBalanceBucket());
        assertEquals(500L, flow.getBalanceBefore());
        assertEquals(750L, flow.getBalanceAfter());
        assertEquals(10L, flow.getAccountId());
        assertEquals(100L, flow.getSubjectId());
        assertEquals(88L, flow.getOrderId());
        assertEquals("ORDER-88", flow.getOrderNo());
        assertEquals(99L, flow.getSettlementRecordId());
        assertEquals("ORDER", flow.getBizType());
        assertEquals("ORDER-88", flow.getBizNo());
        assertEquals(LedgerService.SETTLE_SETTLED, flow.getSettlementStatus());
        assertEquals("STORE", flow.getRoleType());
        assertNotNull(flow.getFlowNo());

        ArgumentCaptor<FundFlow> captor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper).insert(captor.capture());
        assertEquals(flow, captor.getValue());
    }

    @Test
    void freezeMovesAvailableBalanceIntoFrozenBucketAndWritesFrozenSnapshot() {
        SubjectAccount account = account(11L, 101L, "STORE", 1_000L, 200L);
        stubSingleAccount(account);

        FundFlow flow = ledgerService.post(posting(account.getSubjectId(), "FREEZE", 300L, LedgerService.BUCKET_FROZEN));

        assertEquals(700L, account.getAvailableBalance());
        assertEquals(500L, account.getFrozenBalance());
        assertFrozenFlow(flow, 200L, 300L, 500L, "in");
    }

    @Test
    void unfreezeMovesFrozenBalanceBackIntoAvailableBucketAndWritesFrozenSnapshot() {
        SubjectAccount account = account(12L, 102L, "STORE", 1_000L, 500L);
        stubSingleAccount(account);

        FundFlow flow = ledgerService.post(posting(account.getSubjectId(), "UNFREEZE", -200L, LedgerService.BUCKET_FROZEN));

        assertEquals(1_200L, account.getAvailableBalance());
        assertEquals(300L, account.getFrozenBalance());
        assertFrozenFlow(flow, 500L, -200L, 300L, "out");
    }

    @Test
    void withdrawOnlyReducesFrozenBucketAndWritesFrozenSnapshot() {
        SubjectAccount account = account(13L, 103L, "STORE", 1_000L, 500L);
        stubSingleAccount(account);

        FundFlow flow = ledgerService.post(posting(account.getSubjectId(), "WITHDRAW", -400L, LedgerService.BUCKET_FROZEN));

        assertEquals(1_000L, account.getAvailableBalance());
        assertEquals(100L, account.getFrozenBalance());
        assertEquals(400L, account.getTotalWithdrawn());
        assertFrozenFlow(flow, 500L, -400L, 100L, "out");
    }

    @Test
    void freezeWithInsufficientAvailableBalanceThrowsAndDoesNotWriteFlow() {
        SubjectAccount account = account(14L, 104L, "STORE", 100L, 0L);
        stubSingleAccount(account);

        assertThrows(LedgerService.InsufficientBalanceException.class,
                () -> ledgerService.post(posting(account.getSubjectId(), "FREEZE", 200L, LedgerService.BUCKET_FROZEN)));

        assertEquals(100L, account.getAvailableBalance());
        assertEquals(0L, account.getFrozenBalance());
        verify(subjectAccountMapper, never()).updateById(any(SubjectAccount.class));
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
    }

    @Test
    void withdrawWithInsufficientFrozenBalanceThrowsAndDoesNotWriteFlow() {
        SubjectAccount account = account(15L, 105L, "STORE", 1_000L, 100L);
        stubSingleAccount(account);

        assertThrows(LedgerService.InsufficientBalanceException.class,
                () -> ledgerService.post(posting(account.getSubjectId(), "WITHDRAW", -200L, LedgerService.BUCKET_FROZEN)));

        assertEquals(1_000L, account.getAvailableBalance());
        assertEquals(100L, account.getFrozenBalance());
        verify(subjectAccountMapper, never()).updateById(any(SubjectAccount.class));
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
    }

    @Test
    void executeSplitSettlesImmediatelyAndIsIdempotentForSameOrder() {
        long orderId = 9_001L;
        String orderNo = "ORDER-9001";
        SplitRule rule = new SplitRule();
        rule.setStoreRatio(1_000);

        SubjectAccount platformAccount = account(21L, 1L, "PLATFORM", 0L, 0L);
        SubjectAccount storeAccount = account(22L, 2L, "STORE", 0L, 0L);
        when(splitRuleMapper.selectOne(any())).thenReturn(rule);
        when(subjectQueryPort.findInvestorOfStore(2L)).thenReturn(null);
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        when(subjectQueryPort.findById(anyLong())).thenAnswer(invocation -> {
            Long subjectId = invocation.getArgument(0);
            return subject(subjectId, subjectId == 1L ? "PLATFORM" : "STORE");
        });
        // ensureAccount 的 selectOne 只需非 null（真正加锁用 selectBySubjectIdForUpdate）
        when(subjectAccountMapper.selectOne(any())).thenReturn(platformAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(anyLong())).thenAnswer(invocation -> {
            Long subjectId = invocation.getArgument(0);
            return subjectId == 1L ? platformAccount : storeAccount;
        });

        AtomicReference<SplitSnapshot> storedSnapshot = new AtomicReference<>();
        when(splitSnapshotMapper.selectOne(any())).thenAnswer(invocation -> storedSnapshot.get());
        doAnswer(invocation -> {
            SplitSnapshot snapshot = invocation.getArgument(0);
            snapshot.setId(501L);
            storedSnapshot.set(snapshot);
            return 1;
        }).when(splitSnapshotMapper).insert(any(SplitSnapshot.class));

        AtomicLong settlementId = new AtomicLong(700L);
        doAnswer(invocation -> {
            SettlementRecord record = invocation.getArgument(0);
            record.setId(settlementId.incrementAndGet());
            return 1;
        }).when(settlementRecordMapper).insert(any(SettlementRecord.class));

        SplitSnapshot first = ledgerService.executeSplit(
                orderId, orderNo, 10_000L, 2, 2L, null, null, 0L,
                List.of(new SplitCalculator.LineItem(3L, 10_000L, 0L, 0L, 2)));
        SplitSnapshot second = ledgerService.executeSplit(
                orderId, orderNo, 10_000L, 2, 2L, null, null, 0L,
                List.of(new SplitCalculator.LineItem(3L, 10_000L, 0L, 0L, 2)));

        assertEquals(501L, first.getId());
        assertEquals(first, second);
        assertEquals(8_000L, platformAccount.getAvailableBalance());
        assertEquals(2_000L, storeAccount.getAvailableBalance());
        assertEquals(0L, platformAccount.getFrozenBalance());
        assertEquals(0L, storeAccount.getFrozenBalance());

        ArgumentCaptor<SettlementRecord> recordCaptor = ArgumentCaptor.forClass(SettlementRecord.class);
        verify(settlementRecordMapper, times(2)).insert(recordCaptor.capture());
        List<SettlementRecord> records = recordCaptor.getAllValues();
        assertEquals(2, records.size());
        for (SettlementRecord record : records) {
            assertEquals(LedgerService.SETTLE_SETTLED, record.getStatus());
            assertEquals(orderId, record.getOrderId());
            assertEquals(501L, record.getSnapshotId());
            assertNotNull(record.getRecordNo());
            assertTrue(record.getAmount() > 0L);
            assertEquals(LocalDate.now(), record.getSettleDate());
            assertEquals(record.getAmount(), record.getOriginalAmount(), "结算记录必须写入分账原金额，供累计冲正使用");
            assertEquals(0L, record.getRefundedAmount());
        }
        SettlementRecord platformRec = records.stream().filter(r -> r.getSubjectId() == 1L).findFirst().orElseThrow();
        SettlementRecord storeRec = records.stream().filter(r -> r.getSubjectId() == 2L).findFirst().orElseThrow();
        assertEquals(8_000L, platformRec.getAmount());
        assertEquals(2_000L, storeRec.getAmount());

        ArgumentCaptor<FundFlow> flowCaptor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper, times(2)).insert(flowCaptor.capture());
        List<FundFlow> flows = flowCaptor.getAllValues();
        assertEquals(2, flows.size());
        for (FundFlow flow : flows) {
            assertEquals("INCOME", flow.getType());
            assertEquals(LedgerService.BUCKET_AVAILABLE, flow.getBalanceBucket());
            assertEquals(LedgerService.SETTLE_SETTLED, flow.getSettlementStatus());
            assertEquals(orderId, flow.getOrderId());
            assertEquals(orderNo, flow.getOrderNo());
            assertEquals("ORDER", flow.getBizType());
            assertEquals(orderNo, flow.getBizNo());
            assertNotNull(flow.getAccountId());
            assertNotNull(flow.getSettlementRecordId());
            assertEquals(0L, flow.getBalanceBefore());
            assertEquals(flow.getAmount(), flow.getChangeAmount());
            assertEquals(flow.getAmount(), flow.getBalanceAfter());
        }
        verify(splitSnapshotMapper, times(1)).insert(any(SplitSnapshot.class));
    }

    @Test
    void legacySettlementTaskUsesFreshLockedRecordAndSkipsRefundedPending() {
        SettlementRecord selected=settlementRecord(820L,210L,9400L,600L,LedgerService.SETTLE_PENDING);
        SettlementRecord canceled=settlementRecord(820L,210L,9400L,600L,LedgerService.SETTLE_CANCELED);
        when(settlementRecordMapper.selectList(any())).thenReturn(List.of(selected));
        when(settlementRecordMapper.selectByIdForUpdate(820L)).thenReturn(canceled);
        assertEquals(0,ledgerService.settleDue(LocalDate.now()));
        verify(fundFlowMapper,never()).insert(any(FundFlow.class));
        verify(settlementRecordMapper,never()).updateById(any(SettlementRecord.class));
    }

    @Test
    void reverseSettledOrderDeductsAvailableBalanceAndWritesNegativeRefundFlow() {
        String orderNo = "ORDER-REFUND-1";
        String refundNo = "REFUND-1";
        long orderId = 9_100L;
        SettlementRecord record = settlementRecord(701L, 201L, orderId, 500L, LedgerService.SETTLE_SETTLED);
        SubjectAccount account = account(31L, 201L, "STORE", 800L, 0L);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(anyLong())).thenReturn(List.of(record));
        stubSingleAccount(account);

        ledgerService.reverseForOrder(orderNo, refundNo);

        assertEquals(300L, account.getAvailableBalance());
        assertEquals(LedgerService.SETTLE_CANCELED, record.getStatus());
        ArgumentCaptor<FundFlow> captor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper).insert(captor.capture());
        FundFlow flow = captor.getValue();
        assertEquals("REFUND", flow.getType());
        assertEquals("out", flow.getDirection());
        assertEquals(LedgerService.BUCKET_AVAILABLE, flow.getBalanceBucket());
        assertEquals(800L, flow.getBalanceBefore());
        assertEquals(-500L, flow.getChangeAmount());
        assertEquals(300L, flow.getBalanceAfter());
        assertEquals(500L, flow.getAmount());
        assertEquals(orderId, flow.getOrderId());
        assertEquals(orderNo, flow.getOrderNo());
        assertEquals(record.getId(), flow.getSettlementRecordId());
        assertEquals("REFUND", flow.getBizType());
        assertEquals(refundNo, flow.getBizNo());
        assertEquals(LedgerService.SETTLE_SETTLED, flow.getSettlementStatus());
        verify(reconcileService, never()).recordOnce(any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    void reverseHistoricalPendingOrderOnlyCancelsSettlementWithoutFabricatingFlow() {
        String orderNo = "ORDER-PENDING-1";
        long orderId = 9_200L;
        SettlementRecord record = settlementRecord(702L, 202L, orderId, 600L, LedgerService.SETTLE_PENDING);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(anyLong())).thenReturn(List.of(record));

        ledgerService.reverseForOrder(orderNo, "REFUND-PENDING-1");

        assertEquals(LedgerService.SETTLE_CANCELED, record.getStatus());
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
        verify(subjectAccountMapper, never()).updateById(any(SubjectAccount.class));
        verify(reconcileService, never()).recordOnce(any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    void reverseSettledOrderWithInsufficientBalanceRollsBackAndRecordsReconcileIssue() {
        String orderNo = "ORDER-REFUND-SHORT";
        String refundNo = "REFUND-SHORT";
        long orderId = 9_300L;
        SettlementRecord record = settlementRecord(703L, 203L, orderId, 500L, LedgerService.SETTLE_SETTLED);
        SubjectAccount account = account(32L, 203L, "STORE", 300L, 0L);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(anyLong())).thenReturn(List.of(record));
        stubSingleAccount(account);

        ledgerService.reverseForOrder(orderNo, refundNo);

        assertEquals(300L, account.getAvailableBalance());
        assertEquals(LedgerService.SETTLE_SETTLED, record.getStatus());
        verify(subjectAccountMapper, never()).updateById(any(SubjectAccount.class));
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
        verify(reconcileService).recordOnce(
                eq(ReconcileIssue.TYPE_REFUND_BALANCE_SHORTAGE),
                eq(orderNo),
                eq(refundNo),
                any(),
                any(),
                eq(200L));
    }

    @Test
    void executeSplitPlatformAbsorbsNegativeDifferenceAndFourTablesStayConsistent() {
        long orderId = 9_400L;
        String orderNo = "ORDER-COUPON-NEG";
        SplitRule rule = new SplitRule();
        rule.setStoreRatio(0);
        rule.setChannelRatio(0);
        rule.setInvestorRatio(0);

        SubjectAccount platformAccount = account(41L, 1L, "PLATFORM", 5_000L, 0L);
        SubjectAccount supplierAccount = account(42L, 3L, "SUPPLIER", 0L, 0L);

        when(splitRuleMapper.selectOne(any())).thenReturn(rule);
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        when(subjectQueryPort.findInvestorOfStore(2L)).thenReturn(null);
        when(subjectQueryPort.findById(anyLong())).thenAnswer(invocation -> {
            long id = ((Number) invocation.getArgument(0)).longValue();
            return subject(id, id == 1L ? "PLATFORM" : "SUPPLIER");
        });
        // ensureAccount 的 selectOne 只需非 null（真正加锁用 selectBySubjectIdForUpdate）
        when(subjectAccountMapper.selectOne(any())).thenReturn(platformAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(anyLong())).thenAnswer(invocation -> {
            Long subjectId = invocation.getArgument(0);
            return subjectId == 1L ? platformAccount : supplierAccount;
        });

        AtomicReference<SplitSnapshot> storedSnapshot = new AtomicReference<>();
        when(splitSnapshotMapper.selectOne(any())).thenAnswer(invocation -> storedSnapshot.get());
        doAnswer(invocation -> {
            SplitSnapshot snapshot = invocation.getArgument(0);
            snapshot.setId(601L);
            storedSnapshot.set(snapshot);
            return 1;
        }).when(splitSnapshotMapper).insert(any(SplitSnapshot.class));

        AtomicLong settlementId = new AtomicLong(800L);
        doAnswer(invocation -> {
            SettlementRecord record = invocation.getArgument(0);
            record.setId(settlementId.incrementAndGet());
            return 1;
        }).when(settlementRecordMapper).insert(any(SettlementRecord.class));

        SplitSnapshot snapshot = ledgerService.executeSplit(
                orderId, orderNo, 1_000L, 1, 2L, null, null, 0L,
                List.of(new SplitCalculator.LineItem(3L, 1_000L, 0L, 2_000L, 1)));

        assertEquals(1_000L, snapshot.getPlatformAmount()
                + snapshot.getStoreAmount() + snapshot.getChannelAmount()
                + snapshot.getInvestorAmount() + snapshot.getSupplierAmount());
        assertEquals(-1_000L, snapshot.getPlatformAmount(), "优惠券成本不足部分由平台承担");
        assertEquals(2_000L, snapshot.getSupplierAmount());
        assertEquals("一致", snapshot.getTotalCheck());

        assertEquals(4_000L, platformAccount.getAvailableBalance());
        assertEquals(2_000L, supplierAccount.getAvailableBalance());

        ArgumentCaptor<SettlementRecord> recordCaptor = ArgumentCaptor.forClass(SettlementRecord.class);
        verify(settlementRecordMapper, times(2)).insert(recordCaptor.capture());
        SettlementRecord platformRecord = recordCaptor.getAllValues().stream()
                .filter(record -> record.getSubjectId() == 1L)
                .findFirst().orElseThrow();
        SettlementRecord supplierRecord = recordCaptor.getAllValues().stream()
                .filter(record -> record.getSubjectId() == 3L)
                .findFirst().orElseThrow();
        assertEquals(-1_000L, platformRecord.getAmount());
        assertEquals(2_000L, supplierRecord.getAmount());

        ArgumentCaptor<FundFlow> flowCaptor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper, times(2)).insert(flowCaptor.capture());
        FundFlow platformFlow = flowCaptor.getAllValues().stream()
                .filter(flow -> flow.getSubjectId() == 1L)
                .findFirst().orElseThrow();
        FundFlow supplierFlow = flowCaptor.getAllValues().stream()
                .filter(flow -> flow.getSubjectId() == 3L)
                .findFirst().orElseThrow();
        assertEquals("ADJUST", platformFlow.getType());
        assertEquals(-1_000L, platformFlow.getChangeAmount());
        assertEquals(platformRecord.getId(), platformFlow.getSettlementRecordId());
        assertEquals("INCOME", supplierFlow.getType());
        assertEquals(2_000L, supplierFlow.getChangeAmount());
        assertEquals(supplierRecord.getId(), supplierFlow.getSettlementRecordId());
    }

    @Test
    void twoPartialRefundsDeductTheirProportionalShares() {
        String orderNo = "ORDER-REFUND-PARTIAL-2";
        String firstRefundNo = "REFUND-PARTIAL-1";
        String secondRefundNo = "REFUND-PARTIAL-2";
        long orderId = 9_410L;
        SettlementRecord record = settlementRecord(811L, 201L, orderId, 1_000L, LedgerService.SETTLE_SETTLED);
        record.setOriginalAmount(1_000L);
        record.setRefundedAmount(0L);
        SubjectAccount account = account(45L, 201L, "STORE", 1_000L, 0L);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(record));
        stubSingleAccount(account);

        ledgerService.reverseForOrder(orderNo, firstRefundNo, 5_000);
        ledgerService.reverseForOrder(orderNo, secondRefundNo, 5_000);

        assertEquals(0L, account.getAvailableBalance());
        assertEquals(0L, record.getAmount());
        assertEquals(1_000L, record.getRefundedAmount());
        verify(fundFlowMapper, times(2)).insert(any(FundFlow.class));
    }

    @Test
    void partialMallRefundOnlyReversesReturnedSuppliersShare() {
        String orderNo = "MALL-MIXED-SUPPLIERS";
        long orderId = 9_412L;
        SettlementRecord first = settlementRecord(821L, 201L, orderId, 400L, LedgerService.SETTLE_SETTLED);
        SettlementRecord second = settlementRecord(822L, 202L, orderId, 700L, LedgerService.SETTLE_SETTLED);
        SubjectAccount firstAccount = account(51L, 201L, "SUPPLIER", 400L, 0L);
        SubjectAccount secondAccount = account(52L, 202L, "SUPPLIER", 700L, 0L);
        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(first, second));
        when(subjectAccountMapper.selectOne(any())).thenReturn(firstAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(201L)).thenReturn(firstAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(202L)).thenReturn(secondAccount);

        // 金额比例四舍五入到 10000 时，带明细的部分退仍不能按整单全退。
        ledgerService.reverseMallAfterSale(orderNo, "RF-MIXED", 10000,
                Map.of(201L, 400L), 0L, 0L, 0L, 0L);

        assertEquals(0L, firstAccount.getAvailableBalance());
        assertEquals(700L, secondAccount.getAvailableBalance());
    }

    @Test
    void partialMallRefundReversesSupplierLeaderAndPlatformComponents() {
        String orderNo = "MALL-THREE-PARTIES";
        long orderId = 9_413L;
        SettlementRecord supplierA = settlementRecord(831L, 201L, orderId, 400L, LedgerService.SETTLE_SETTLED);
        SettlementRecord supplierB = settlementRecord(832L, 202L, orderId, 700L, LedgerService.SETTLE_SETTLED);
        SettlementRecord leader = settlementRecord(833L, 301L, orderId, 100L, LedgerService.SETTLE_SETTLED);
        SettlementRecord commission = settlementRecord(834L, 1L, orderId, 200L, LedgerService.SETTLE_SETTLED);
        SettlementRecord bonus = settlementRecord(835L, 1L, orderId, 600L, LedgerService.SETTLE_SETTLED);
        SubjectAccount a = account(61L, 201L, "SUPPLIER", 400L, 0L);
        SubjectAccount b = account(62L, 202L, "SUPPLIER", 700L, 0L);
        SubjectAccount l = account(63L, 301L, "LEADER", 100L, 0L);
        SubjectAccount p = account(64L, 1L, "PLATFORM", 800L, 0L);
        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId))
                .thenReturn(List.of(commission, bonus, supplierA, supplierB, leader));
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        when(subjectAccountMapper.selectOne(any())).thenReturn(a);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(201L)).thenReturn(a);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(202L)).thenReturn(b);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(301L)).thenReturn(l);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(1L)).thenReturn(p);

        ledgerService.reverseMallAfterSale(orderNo, "RF-THREE", 5000,
                Map.of(201L, 400L, 301L, 100L), 200L, 300L, 200L, 600L);

        assertEquals(0L, a.getAvailableBalance());
        assertEquals(700L, b.getAvailableBalance());
        assertEquals(0L, l.getAvailableBalance());
        assertEquals(300L, p.getAvailableBalance());
        assertEquals(0L, commission.getAmount());
        assertEquals(300L, bonus.getAmount());
    }

    @Test
    void partialMallRefundCreditsBackPlatformLoss() {
        String orderNo = "MALL-PLATFORM-LOSS";
        long orderId = 9_414L;
        SettlementRecord loss = settlementRecord(836L, 1L, orderId, -100L, LedgerService.SETTLE_SETTLED);
        SubjectAccount platform = account(65L, 1L, "PLATFORM", 900L, 0L);
        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(loss));
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        stubSingleAccount(platform);

        ledgerService.reverseMallAfterSale(orderNo, "RF-LOSS", 5000,
                Map.of(), 0L, -100L, 0L, -100L);

        assertEquals(1_000L, platform.getAvailableBalance());
        assertEquals(0L, loss.getAmount());
        ledgerService.reverseForOrder(orderNo, "RF-FINAL", 10000);
        assertEquals(1_000L, platform.getAvailableBalance());
        assertEquals(LedgerService.SETTLE_CANCELED, loss.getStatus());
    }

    @Test
    void cumulativePartialRefundNeverExceedsOriginalAmount() {
        String orderNo = "ORDER-REFUND-PARTIAL-CLAMP";
        long orderId = 9_411L;
        SettlementRecord record = settlementRecord(812L, 201L, orderId, 1_000L, LedgerService.SETTLE_SETTLED);
        record.setOriginalAmount(1_000L);
        record.setRefundedAmount(0L);
        SubjectAccount account = account(46L, 201L, "STORE", 1_000L, 0L);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(record));
        stubSingleAccount(account);

        ledgerService.reverseForOrder(orderNo, "REFUND-CLAMP-1", 12_000);
        ledgerService.reverseForOrder(orderNo, "REFUND-CLAMP-2", 10_000);

        assertEquals(0L, account.getAvailableBalance());
        assertEquals(LedgerService.SETTLE_CANCELED, record.getStatus());
        verify(fundFlowMapper, times(1)).insert(any(FundFlow.class));
    }

    void reverseIsIdempotentWhenTheSameOrderIsConsumedAgain() {
        String orderNo = "ORDER-REFUND-DUP";
        String refundNo = "REFUND-DUP";
        long orderId = 9_401L;
        SettlementRecord record = settlementRecord(801L, 201L, orderId, 500L, LedgerService.SETTLE_SETTLED);
        SubjectAccount account = account(43L, 201L, "STORE", 800L, 0L);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(record));
        stubSingleAccount(account);

        ledgerService.reverseForOrder(orderNo, refundNo);
        ledgerService.reverseForOrder(orderNo, refundNo);

        assertEquals(300L, account.getAvailableBalance());
        assertEquals(LedgerService.SETTLE_CANCELED, record.getStatus());
        verify(subjectAccountMapper, times(1)).updateById(account);
        verify(fundFlowMapper, times(1)).insert(any(FundFlow.class));
        verify(settlementRecordMapper, times(1)).updateStatusIfCurrent(
                record.getId(), LedgerService.SETTLE_SETTLED, LedgerService.SETTLE_CANCELED);
    }

    @Test
    void reverseNegativePlatformRecordRestoresPlatformBalanceWithAdjustFlow() {
        String orderNo = "ORDER-REFUND-NEG";
        String refundNo = "REFUND-NEG";
        long orderId = 9_402L;
        SettlementRecord record = settlementRecord(802L, 1L, orderId, -1_000L, LedgerService.SETTLE_SETTLED);
        SubjectAccount account = account(44L, 1L, "PLATFORM", 4_000L, 0L);

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(record));
        stubSingleAccount(account);

        ledgerService.reverseForOrder(orderNo, refundNo);

        assertEquals(5_000L, account.getAvailableBalance());
        assertEquals(LedgerService.SETTLE_CANCELED, record.getStatus());
        ArgumentCaptor<FundFlow> captor = ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper).insert(captor.capture());
        FundFlow flow = captor.getValue();
        assertEquals("ADJUST", flow.getType());
        assertEquals("in", flow.getDirection());
        assertEquals(1_000L, flow.getChangeAmount());
        assertEquals(4_000L, flow.getBalanceBefore());
        assertEquals(5_000L, flow.getBalanceAfter());
    }

    @Test
    void reverseUnknownSettlementStatusFailsWithoutWritingFundFlow() {
        String orderNo = "ORDER-REFUND-UNKNOWN";
        long orderId = 9_403L;
        SettlementRecord record = settlementRecord(803L, 201L, orderId, 500L, "UNKNOWN");

        when(splitSnapshotMapper.selectOrderIdByNo(orderNo)).thenReturn(orderId);
        when(settlementRecordMapper.selectByOrderIdForUpdate(orderId)).thenReturn(List.of(record));

        assertThrows(IllegalStateException.class, () -> ledgerService.reverseForOrder(orderNo, "REFUND-UNKNOWN"));
        verify(fundFlowMapper, never()).insert(any(FundFlow.class));
        verify(subjectAccountMapper, never()).updateById(any(SubjectAccount.class));
    }
    private LedgerService.Posting posting(long subjectId, String type, long changeAmount, String bucket) {
        return new LedgerService.Posting(
                subjectId,
                "STORE",
                type,
                changeAmount,
                bucket,
                null,
                null,
                null,
                "WITHDRAWAL",
                "WD-1",
                null,
                "test");
    }

    private SubjectAccount account(long id, long subjectId, String roleType, long available, long frozen) {
        SubjectAccount account = new SubjectAccount();
        account.setId(id);
        account.setSubjectId(subjectId);
        account.setRoleType(roleType);
        account.setAvailableBalance(available);
        account.setFrozenBalance(frozen);
        account.setTotalIncome(0L);
        account.setTotalWithdrawn(0L);
        return account;
    }

    private SettlementRecord settlementRecord(long id, long subjectId, long orderId, long amount, String status) {
        SettlementRecord record = new SettlementRecord();
        record.setId(id);
        record.setRecordNo("SR-" + id);
        record.setSubjectId(subjectId);
        record.setOrderId(orderId);
        record.setAmount(amount);
        record.setStatus(status);
        return record;
    }

    private SubjectQueryPort.SubjectView subject(Long id, String type) {
        SubjectQueryPort.SubjectView view = new SubjectQueryPort.SubjectView();
        view.setId(id);
        view.setSubjectType(type);
        return view;
    }

    private void stubSingleAccount(SubjectAccount account) {
        when(subjectAccountMapper.selectOne(any())).thenReturn(account);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(eq(account.getSubjectId()))).thenReturn(account);
    }

    private void assertFrozenFlow(FundFlow flow, long before, long change, long after, String direction) {
        assertEquals("WITHDRAWAL", flow.getBizType());
        assertEquals("WD-1", flow.getBizNo());
        assertEquals(LedgerService.BUCKET_FROZEN, flow.getBalanceBucket());
        assertEquals(before, flow.getBalanceBefore());
        assertEquals(change, flow.getChangeAmount());
        assertEquals(after, flow.getBalanceAfter());
        assertEquals(direction, flow.getDirection());
        assertEquals(Math.abs(change), flow.getAmount());
    }

    @Test
    void mallOrderWithLeaderSettlesCommissionToLeaderAndNoStoreShare() {
        long orderId = 9_700L;
        String orderNo = "ORDER-MALL-LEADER";

        SubjectAccount platformAccount = account(21L, 1L, "PLATFORM", 0L, 0L);
        SubjectAccount leaderAccount = account(23L, 9L, "LEADER", 0L, 0L);
        SubjectAccount supplierAccount = account(24L, 3L, "SUPPLIER", 0L, 0L);
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        when(subjectQueryPort.findById(anyLong())).thenAnswer(invocation -> {
            Long subjectId = invocation.getArgument(0);
            return subject(subjectId, subjectId == 1L ? "PLATFORM"
                    : subjectId == 3L ? "SUPPLIER"
                    : "LEADER");
        });
        when(subjectAccountMapper.selectOne(any())).thenReturn(platformAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(anyLong())).thenAnswer(invocation -> {
            Long subjectId = invocation.getArgument(0);
            return subjectId == 1L ? platformAccount
                    : subjectId == 3L ? supplierAccount : leaderAccount;
        });

        AtomicReference<SplitSnapshot> storedSnapshot = new AtomicReference<>();
        when(splitSnapshotMapper.selectOne(any())).thenAnswer(invocation -> storedSnapshot.get());
        doAnswer(invocation -> {
            SplitSnapshot snapshot = invocation.getArgument(0);
            snapshot.setId(601L);
            storedSnapshot.set(snapshot);
            return 1;
        }).when(splitSnapshotMapper).insert(any(SplitSnapshot.class));

        AtomicLong settlementId = new AtomicLong(800L);
        doAnswer(invocation -> {
            SettlementRecord record = invocation.getArgument(0);
            record.setId(settlementId.incrementAndGet());
            return 1;
        }).when(settlementRecordMapper).insert(any(SettlementRecord.class));

        // 实付 2200 = 售价 1000×2 + 分销佣金 100×2；供应商成本 400×2 = 800；平台提成 50×2 = 100
        SplitSnapshot snapshot = ledgerService.executeSplit(
                orderId, orderNo, 2_200L, 2, null, null, null, null, null, 0L,
                List.of(new SplitCalculator.LineItem(3L, 2_200L, 50L, 400L, 2, 100L)),
                true, 9L);

        assertEquals(601L, snapshot.getId());
        assertEquals(200L, snapshot.getLeaderAmount(), "团长分佣 = 100 × 2 件");
        assertEquals(0L, snapshot.getStoreAmount(), "商城订单不发门店提成");
        assertEquals(0L, snapshot.getChannelAmount());
        assertEquals(0L, snapshot.getInvestorAmount(), "本阶段商城不计算投资人份额");
        assertEquals(1_200L, snapshot.getPlatformAmount());
        assertEquals(200L, leaderAccount.getAvailableBalance());
        assertEquals(800L, supplierAccount.getAvailableBalance());

        ArgumentCaptor<SettlementRecord> recordCaptor = ArgumentCaptor.forClass(SettlementRecord.class);
        verify(settlementRecordMapper, atLeast(3)).insert(recordCaptor.capture());
        List<SettlementRecord> records = recordCaptor.getAllValues();
        assertTrue(records.stream().anyMatch(r -> r.getSubjectId() == 9L && r.getAmount() == 200L),
                "团长应有一条 200 分结算记录");
        assertTrue(records.stream().noneMatch(r -> r.getSubjectId() == 2L),
                "门店、渠道和投资人都不应有商城订单结算记录");
    }

    @Test
    void promotionMallSplitCreditsOnePersonalAccountWithSeparateIncomeFlows() {
        SubjectAccount platformAccount=account(21L,1L,"PLATFORM",0L,0L);
        SubjectAccount promoterAccount=account(23L,9L,"PROMOTER",0L,0L);
        SubjectAccount supplierAccount=account(24L,3L,"SUPPLIER",0L,0L);
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        when(subjectQueryPort.findById(anyLong())).thenAnswer(i->{long id=i.getArgument(0);return subject(id,id==1?"PLATFORM":id==3?"SUPPLIER":"PROMOTER");});
        when(subjectAccountMapper.selectOne(any())).thenReturn(platformAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(anyLong())).thenAnswer(i->{long id=i.getArgument(0);return id==1?platformAccount:id==3?supplierAccount:promoterAccount;});
        doAnswer(i->{((SplitSnapshot)i.getArgument(0)).setId(10L);return 1;}).when(splitSnapshotMapper).insert(any(SplitSnapshot.class));
        AtomicLong id=new AtomicLong(20);
        doAnswer(i->{((SettlementRecord)i.getArgument(0)).setId(id.incrementAndGet());return 1;}).when(settlementRecordMapper).insert(any(SettlementRecord.class));
        var rule=new com.wuling.common.mq.event.MallPromotionSnapshot(91L,9L,2000,300,50,500,1,"PARTNER_COUNTY","AMBASSADOR","AMBASSADOR",10000);
        SplitSnapshot snapshot=ledgerService.executeSplit(100L,"MO-PROMO",10000L,1,null,null,null,null,null,0L,
                List.of(new SplitCalculator.LineItem(3L,10000,0L,8000L,1,0L)),true,null,rule,true,LocalDate.of(2026,12,29));
        assertEquals(1450L,snapshot.getPromotionCommission());
        assertEquals(50L,snapshot.getPromotionRegionReward());
        assertEquals(1500L,promoterAccount.getAvailableBalance());
        assertEquals(500L,platformAccount.getAvailableBalance());
        assertEquals(8000L,supplierAccount.getAvailableBalance());
        ArgumentCaptor<FundFlow> flows=ArgumentCaptor.forClass(FundFlow.class);
        verify(fundFlowMapper,times(4)).insert(flows.capture());
        assertTrue(flows.getAllValues().stream().anyMatch(f->"PROMOTION_COMMISSION".equals(f.getBizType())&&f.getAmount()==1450L));
        assertTrue(flows.getAllValues().stream().anyMatch(f->"PROMOTION_REGION".equals(f.getBizType())&&f.getAmount()==50L));
    }

    @Test
    void mallOrderWithoutLeaderCreditsCommissionToPlatform() {
        SubjectAccount platformAccount = account(21L, 1L, "PLATFORM", 0L, 0L);
        when(subjectQueryPort.findFirstByType("PLATFORM")).thenReturn(1L);
        when(subjectQueryPort.findById(anyLong())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            return subject(id, id == 1L ? "PLATFORM" : "SUPPLIER");
        });
        when(subjectAccountMapper.selectOne(any())).thenReturn(platformAccount);
        when(subjectAccountMapper.selectBySubjectIdForUpdate(anyLong())).thenReturn(platformAccount);
        when(splitSnapshotMapper.selectOne(any())).thenReturn(null);
        doAnswer(invocation -> {
            ((SplitSnapshot) invocation.getArgument(0)).setId(602L);
            return 1;
        }).when(splitSnapshotMapper).insert(any(SplitSnapshot.class));
        doAnswer(invocation -> {
            ((SettlementRecord) invocation.getArgument(0)).setId(901L);
            return 1;
        }).when(settlementRecordMapper).insert(any(SettlementRecord.class));

        SplitSnapshot snapshot = ledgerService.executeSplit(
                9_701L, "ORDER-MALL-NO-LEADER", 2L, 1,
                null, null, null, null, null, 0L,
                List.of(new SplitCalculator.LineItem(3L, 2L, 0L, 0L, 1, 1L)),
                true, null);

        assertEquals(0L, snapshot.getLeaderAmount());
        assertEquals(2L, snapshot.getPlatformAmount());
        assertEquals(2L, snapshot.getPlatformBonus());
        assertEquals(2L, platformAccount.getAvailableBalance());
    }
}
