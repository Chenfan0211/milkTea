package com.wuling.trade.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.mq.MqConstants;
import com.wuling.common.mq.event.CouponEvent;
import com.wuling.common.mq.event.OrderRefundedEvent;
import com.wuling.common.outbox.OutboxService;
import com.wuling.trade.entity.Order;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.entity.Refund;
import com.wuling.trade.mapper.OrderItemMapper;
import com.wuling.trade.mapper.OrderMapper;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.mapper.RefundMapper;
import com.wuling.trade.pay.storedvalue.StoredValueBalancePort;
import com.wuling.trade.port.SettlementQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RefundServiceStatusTest {

    private static final String ORDER_NO = "O202609260001";
    private static final String REFUND_NO = "RF202609260001";
    private static final Long ORDER_ID = 1L;
    private static final Long REFUND_ID = 11L;
    private static final Long AMOUNT = 1000L;

    private OrderMapper orderMapper;
    private RefundMapper refundMapper;
    private PaymentMapper paymentMapper;
    private SettlementQueryPort settlementQueryPort;
    private OrderService orderService;
    private PaymentGatewayResolver gatewayResolver;
    private PaymentGateway paymentGateway;
    private OutboxService outboxService;
    private StoredValueBalancePort storedValueBalancePort;
    private RefundService service;
    private final java.util.concurrent.atomic.AtomicReference<Refund> insertedRefund=new java.util.concurrent.atomic.AtomicReference<>();

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Refund.class);
        orderMapper = mock(OrderMapper.class);
        refundMapper = mock(RefundMapper.class);
        paymentMapper = mock(PaymentMapper.class);
        settlementQueryPort = mock(SettlementQueryPort.class);
        orderService = mock(OrderService.class);
        when(orderService.lockForUpdate(ORDER_NO)).thenAnswer(invocation -> orderMapper.selectById(ORDER_ID));
        gatewayResolver = mock(PaymentGatewayResolver.class);
        paymentGateway = mock(PaymentGateway.class);
        outboxService = mock(OutboxService.class);
        storedValueBalancePort = mock(StoredValueBalancePort.class);
        service = new RefundService(
                orderMapper,
                mock(OrderItemMapper.class),
                refundMapper,
                paymentMapper,
                settlementQueryPort,
                orderService,
                gatewayResolver,
                outboxService,
                storedValueBalancePort);
        Payment originalPayment = new Payment();
        originalPayment.setOrderNo(ORDER_NO);
        originalPayment.setChannel("MOCK");
        originalPayment.setAmount(AMOUNT);
        originalPayment.setStandardStatus("PAID");
        when(paymentMapper.selectOne(any(Wrapper.class))).thenReturn(originalPayment);
        when(gatewayResolver.forPayment(any())).thenReturn(paymentGateway);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(refundMapper.archiveVerifiedAttempt(org.mockito.ArgumentMatchers.anyLong(),anyString(),anyString(),any())).thenReturn(1);
        doAnswer(invocation->{Refund refund=invocation.getArgument(0);refund.setId(REFUND_ID);insertedRefund.set(refund);return 1;})
                .when(refundMapper).insert(any(Refund.class));
        when(refundMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation->insertedRefund.get());
        when(refundMapper.selectById(REFUND_ID)).thenAnswer(invocation->insertedRefund.get());
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("refundService", service);
        ReflectionTestUtils.setField(service, "self", beans.getBeanProvider(RefundService.class));
    }

    @Test
    void paidOrderCanBeAcceptedForRefund() {
        Order order = order(OrderService.STATUS_PAID, null);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), eq("user cancel")))
                .thenReturn(null);
        doAnswer(invocation -> {
            Refund refund = invocation.getArgument(0);
            refund.setId(REFUND_ID);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        service.refund(ORDER_NO, "user cancel");

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        assertEquals(RefundService.STATUS_REFUNDING, captor.getValue().getStatus());
        assertEquals(OrderService.STATUS_PAID, order.getStatus());
        verify(orderService).markRefundPending(order);
    }

    @Test
    void completedOrderCanBeAcceptedForRefund() {
        Order order = order(OrderService.STATUS_COMPLETED, null);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), eq("after verify")))
                .thenReturn(null);
        doAnswer(invocation -> {
            Refund refund = invocation.getArgument(0);
            refund.setId(REFUND_ID);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        service.refund(ORDER_NO, "after verify");

        assertEquals(OrderService.STATUS_COMPLETED, order.getStatus());
        verify(orderService).markRefundPending(order);
        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void legacyVerifiedOrderCannotRefund() {
        assertRefundRejected("VERIFIED", null);
    }

    @Test
    void canceledOrderCannotRefund() {
        assertRefundRejected(OrderService.STATUS_CANCELED, "REFUNDED");
    }

    @Test
    void refundPendingCannotBeAppliedAgain() {
        assertRefundRejected(OrderService.STATUS_PAID, "PENDING");
    }

    @Test
    void unacceptedGatewayRemainsPendingUntilVerifiedFailureAndKeepsPaid() {
        Order order = order(OrderService.STATUS_PAID, null);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), any()))
                .thenReturn(new PaymentGateway.RefundApplyResult(false, null, "declined"));
        doAnswer(invocation -> {
            Refund refund = invocation.getArgument(0);
            refund.setId(REFUND_ID);
            insertedRefund.set(refund);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        service.refund(ORDER_NO, "user cancel");

        Refund intent=insertedRefund.get();
        verify(paymentGateway,never()).refund(anyString(),anyString(),org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyLong(),any());
        assertEquals(RefundService.STATUS_REFUNDING,intent.getStatus());
        service.processPendingRefund(ORDER_NO,intent.getRefundNo());
        assertEquals("UNKNOWN",intent.getDispatchState());
        assertEquals(RefundService.STATUS_REFUNDING,intent.getStatus());
        verify(orderService,never()).markRefundFailed(order);
        when(paymentGateway.queryRefundVerifiedAmounts(ORDER_NO,intent.getRefundNo(),AMOUNT,AMOUNT)).thenReturn("CLOSED");
        service.processPendingRefund(ORDER_NO,intent.getRefundNo());
        verify(orderService).markRefundFailed(order);
        assertEquals(OrderService.STATUS_PAID, order.getStatus());
    }

    @Test
    void verifiedFailedGatewayKeepsCompletedOrderCompleted() {
        Order order = order(OrderService.STATUS_COMPLETED, null);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), any()))
                .thenReturn(new PaymentGateway.RefundApplyResult(false, null, "declined"));
        doAnswer(invocation -> {
            Refund refund = invocation.getArgument(0);
            refund.setId(REFUND_ID);
            insertedRefund.set(refund);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        service.refund(ORDER_NO, "after verify");

        Refund intent=insertedRefund.get();
        service.processPendingRefund(ORDER_NO,intent.getRefundNo());
        verify(orderService,never()).markRefundFailed(order);
        when(paymentGateway.queryRefundVerifiedAmounts(ORDER_NO,intent.getRefundNo(),AMOUNT,AMOUNT)).thenReturn("CLOSED");
        service.processPendingRefund(ORDER_NO,intent.getRefundNo());
        verify(orderService).markRefundFailed(order);
        assertEquals(OrderService.STATUS_COMPLETED, order.getStatus());
    }

    @Test
    void successfulRefundResultMarksOrderRefunded() {
        Refund refund = refund(RefundService.STATUS_REFUNDING);
        Order order = order(OrderService.STATUS_PAID, "PENDING");
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));

        service.onRefundResult(REFUND_NO, true, null);

        verify(orderService).markRefunded(order);
    }

    @Test
    void successfulSettledRefundEnqueuesReverseAndCouponRestoreEvents() {
        Refund refund = refund(RefundService.STATUS_REFUNDING);
        Order order = order(OrderService.STATUS_COMPLETED, "PENDING");
        order.setUserId(9L);
        order.setCouponId(77L);
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, true));

        service.onRefundResult(REFUND_NO, true, null);

        ArgumentCaptor<Object> reversePayload = ArgumentCaptor.forClass(Object.class);
        verify(outboxService).enqueue(
                eq("ORDER"),
                eq(ORDER_NO),
                eq("ORDER_REFUNDED"),
                eq(MqConstants.FINANCE_REVERSE_ROUTING_KEY),
                eq(ORDER_NO),
                reversePayload.capture());
        OrderRefundedEvent reverseEvent = (OrderRefundedEvent) reversePayload.getValue();
        assertEquals(ORDER_ID, reverseEvent.getOrderId());
        assertEquals(ORDER_NO, reverseEvent.getOrderNo());
        assertEquals(AMOUNT, reverseEvent.getRefundAmount());
        assertEquals(REFUND_NO, reverseEvent.getRefundNo());

        ArgumentCaptor<Object> couponPayload = ArgumentCaptor.forClass(Object.class);
        verify(outboxService).enqueue(
                eq("ORDER"),
                eq(ORDER_NO),
                eq("COUPON_RESTORE_REFUND"),
                eq(MqConstants.COUPON_EVENT_ROUTING_KEY),
                eq(ORDER_NO),
                couponPayload.capture());
        CouponEvent restoreEvent = (CouponEvent) couponPayload.getValue();
        assertEquals(CouponEvent.ACTION_RESTORE_REFUND, restoreEvent.getAction());
        assertEquals(9L, restoreEvent.getUserId());
        assertEquals(77L, restoreEvent.getUserCouponId());
        assertEquals(ORDER_NO, restoreEvent.getOrderNo());
    }

    @Test
    void successfulUnsettledRefundWithCouponOnlyEnqueuesRestoreEvent() {
        Refund refund = refund(RefundService.STATUS_REFUNDING);
        Order order = order(OrderService.STATUS_PAID, "PENDING");
        order.setUserId(9L);
        order.setCouponId(88L);
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));

        service.onRefundResult(REFUND_NO, true, null);

        verify(outboxService).enqueue(
                eq("ORDER"),
                eq(ORDER_NO),
                eq("COUPON_RESTORE_REFUND"),
                eq(MqConstants.COUPON_EVENT_ROUTING_KEY),
                eq(ORDER_NO),
                any());
        verify(outboxService, never()).enqueue(
                anyString(), anyString(), eq("ORDER_REFUNDED"), anyString(), anyString(), any());
    }

    @Test
    void storedValueRefundUsesStableBizNoAndNeverCallsPaymentGateway() {
        Order order = order(OrderService.STATUS_PAID, null);
        order.setUserId(9L);
        Payment payment = new Payment();
        payment.setOrderNo(ORDER_NO);
        payment.setChannel("STORED_VALUE");
        payment.setStandardStatus("PAID");
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(paymentMapper.selectOne(any(Wrapper.class))).thenReturn(payment);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        doAnswer(invocation -> {
            Refund refund = invocation.getArgument(0);
            refund.setId(REFUND_ID);
            insertedRefund.set(refund);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        service.refund(ORDER_NO, "stored value cancel");

        verifyNoInteractions(storedValueBalancePort);
        service.processPendingRefund(ORDER_NO,insertedRefund.get().getRefundNo());
        verify(storedValueBalancePort).refund(9L, AMOUNT, "REFUND:" + ORDER_NO, 9L);
        verifyNoInteractions(gatewayResolver, paymentGateway, outboxService);
    }
    @Test
    void failedRefundResultMarksOrderRefundFailed() {
        Refund refund = refund(RefundService.STATUS_REFUNDING);
        Order order = order(OrderService.STATUS_PAID, "PENDING");
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);

        service.onRefundResult(REFUND_NO, false, "closed");

        verify(orderService).markRefundFailed(order);
    }

    @Test
    void retryMarksOrderRefundPendingAgain() {
        Refund refund = refund(RefundService.STATUS_FAILED);
        Order order = order(OrderService.STATUS_PAID, "FAILED");
        when(refundMapper.selectById(REFUND_ID)).thenReturn(refund);
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), any()))
                .thenReturn(null);

        service.retry(REFUND_ID);

        verify(orderService).markRefundPending(order);
        verify(refundMapper).update(isNull(), any());
        assertEquals(RefundService.STATUS_REFUNDING, refund.getStatus());
        assertEquals("READY",refund.getDispatchState());
        verify(paymentGateway,never()).refund(anyString(),anyString(),org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyLong(),any());
    }
    @Test
    void syncRefundStatusByRefundNoReturnsLatestStatusAndAdvanced() {
        Refund refund = refund(RefundService.STATUS_REFUNDING);
        refund.setOrderNo(ORDER_NO);
        Order order = order(OrderService.STATUS_PAID, "PENDING");
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(refundMapper.selectById(REFUND_ID)).thenReturn(refund);
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(refund);
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.queryRefundVerifiedAmounts(ORDER_NO, REFUND_NO,AMOUNT,AMOUNT)).thenReturn("SUCCESS");

        RefundService.RefundSyncResult result = service.syncRefundStatusByRefundNo(REFUND_NO);

        assertEquals(REFUND_NO, result.refundNo());
        assertEquals(ORDER_NO, result.orderNo());
        assertEquals(true, result.advanced());
    }

    @Test
    void syncRefundStatusByRefundNoNotFoundThrows() {
        when(refundMapper.selectOne(any(Wrapper.class))).thenReturn(null);

        BusinessException ex = assertThrows(
                BusinessException.class, () -> service.syncRefundStatusByRefundNo(REFUND_NO));

        assertEquals(ResultCode.NOT_FOUND, ex.getCode());
    }


    @Test
    @DisplayName("已提交本地退款意图且启用即时处理时，会在提交后首次发送渠道")
    void quickDispatchCallsGatewayOnlyAfterIntentCommit() throws Exception {
        enableQuickRecheck(0L);

        Order order = order(OrderService.STATUS_PAID, null);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), isNull()))
                .thenReturn(new PaymentGateway.RefundApplyResult(true, "3RD1", null));
        when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        doAnswer(invocation -> {
            Refund r = invocation.getArgument(0);
            r.setId(REFUND_ID);
            insertedRefund.set(r);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.refund(ORDER_NO, null);
            verify(paymentGateway,never()).refund(anyString(),anyString(),org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyLong(),any());
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        // 即时重查是异步的：轮询等待其完成（最多 2 秒）
        long deadline = System.currentTimeMillis() + 2000;
        boolean queried = false;
        while (System.currentTimeMillis() < deadline) {
            try {
                verify(paymentGateway, org.mockito.Mockito.atLeastOnce())
                        .refund(eq(ORDER_NO), anyString(),eq(AMOUNT),eq(AMOUNT),isNull());
                queried = true;
                break;
            } catch (AssertionError ignored) {
                Thread.sleep(20);
            }
        }
        assertTrue(queried, "提交退款意图后即应发送原号到渠道");
    }

    @Test
    @DisplayName("关闭即时重查时不得发起主动查询（仅依赖回调与定时兜底）")
    void quickRecheckDisabledDoesNotQuery() throws Exception {
        enableQuickRecheck(-1L);

        Order order = order(OrderService.STATUS_PAID, null);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);
        when(settlementQueryPort.query(ORDER_ID)).thenReturn(settlement(false, false));
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(paymentGateway.refund(eq(ORDER_NO), anyString(), eq(AMOUNT), eq(AMOUNT), isNull()))
                .thenReturn(new PaymentGateway.RefundApplyResult(true, "3RD1", null));
        doAnswer(invocation -> {
            Refund r = invocation.getArgument(0);
            r.setId(REFUND_ID);
            return 1;
        }).when(refundMapper).insert(any(Refund.class));

        service.refund(ORDER_NO, null);
        Thread.sleep(200);

        verify(paymentGateway, never()).queryRefund(anyString(), anyString());
        verify(paymentGateway, never()).queryRefundVerifiedAmounts(anyString(),anyString(),org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyLong());
        verify(paymentGateway,never()).refund(anyString(),anyString(),org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.anyLong(),any());
    }

    /** 通过反射设置 {@code quickRecheckEnabled / quickRecheckDelayMs}，避免为测试污染生产代码。 */
    private void enableQuickRecheck(long delayMs) throws Exception {
        java.lang.reflect.Field enabled =
                RefundService.class.getDeclaredField("quickRecheckEnabled");
        enabled.setAccessible(true);
        enabled.setBoolean(service, delayMs >= 0);
        java.lang.reflect.Field delay =
                RefundService.class.getDeclaredField("quickRecheckDelayMs");
        delay.setAccessible(true);
        delay.setLong(service, Math.max(0L, delayMs));
    }

    private void assertRefundRejected(String status, String refundStatus) {
        Order order = order(status, refundStatus);
        when(orderService.lockForUpdate(ORDER_NO)).thenReturn(order);

        BusinessException ex = assertThrows(
                BusinessException.class, () -> service.refund(ORDER_NO, "test"));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verify(orderService, never()).markRefundPending(any(Order.class));
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    private Order order(String status, String refundStatus) {
        Order order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo(ORDER_NO);
        order.setStoreSubjectId(9L);
        order.setPaidAmount(AMOUNT);
        order.setStatus(status);
        order.setRefundStatus(refundStatus);
        return order;
    }

    private Refund refund(String status) {
        Refund refund = new Refund();
        refund.setId(REFUND_ID);
        refund.setRefundNo(REFUND_NO);
        refund.setOrderId(ORDER_ID);
        refund.setOrderNo(ORDER_NO);
        refund.setAmount(AMOUNT);
        refund.setOriginalAmount(AMOUNT);
        refund.setStatus(status);
        return refund;
    }

    private SettlementQueryPort.SettlementStatus settlement(boolean settled, boolean hasSettlement) {
        SettlementQueryPort.SettlementStatus status = new SettlementQueryPort.SettlementStatus();
        status.setSettled(settled);
        status.setHasSettlement(hasSettlement);
        return status;
    }
}
