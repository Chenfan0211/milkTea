package com.wuling.trade.pay.giftcard;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.wuling.common.alert.AlertChannel;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.service.PaymentGateway;
import com.wuling.trade.service.PaymentGatewayResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GiftCardRefundServiceTest {

    private static final String ORDER_NO = "GC202609260001";
    private static final Long USER_ID = 7L;
    private static final Long AMOUNT = 8800L;

    private GiftCardOrderPort orderPort;
    private PaymentGatewayResolver gatewayResolver;
    private PaymentGateway paymentGateway;
    private PaymentMapper paymentMapper;
    private AlertChannel alertChannel;
    private GiftCardRefundService service;
    private PlatformTransactionManager tx;

    @BeforeEach
    void setUp() {
        orderPort = mock(GiftCardOrderPort.class);
        gatewayResolver = mock(PaymentGatewayResolver.class);
        paymentGateway = mock(PaymentGateway.class);
        paymentMapper = mock(PaymentMapper.class);
        alertChannel = mock(AlertChannel.class);
        tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(paymentMapper.update(any(Payment.class), any(Wrapper.class))).thenReturn(1);
        when(paymentGateway.channel()).thenReturn("WXPAY");
        when(paymentGateway.fundMerchantNo()).thenReturn("original-wx-merchant");
        when(gatewayResolver.forPayment(any(Payment.class))).thenReturn(paymentGateway);
        when(orderPort.findRefund(eq(ORDER_NO), anyString())).thenAnswer(invocation ->
                new GiftCardOrderPort.RefundView(1L, ORDER_NO, invocation.getArgument(1), AMOUNT, "REFUNDING", true));
        service = new GiftCardRefundService(
                orderPort, gatewayResolver, paymentMapper, alertChannel, tx);
    }

    @Test
    void refundRejectsAnotherUsersOrder() {
        GiftCardOrderPort.GiftCardOrderView order = refundableOrder();
        order.setUserId(99L);
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(order);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.FORBIDDEN, ex.getCode());
        verify(orderPort, never()).refundBegin(anyString(), anyString());
    }

    @Test
    void demoOrHistoricalOrderRequiresManualRefund() {
        GiftCardOrderPort.GiftCardOrderView order = refundableOrder();
        order.setTransactionId("DEMO-" + ORDER_NO);
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(order);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verify(orderPort, never()).refundBegin(anyString(), anyString());
    }

    @Test
    void acceptedRefundReturnsRefundingState() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(payment()));
        when(gatewayResolver.isMockChannel()).thenReturn(false);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(orderPort.refundBegin(ORDER_NO, "不需要了"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));
        when(paymentGateway.refund(
                ORDER_NO, "GR202609260001", AMOUNT, "不需要了"))
                .thenReturn(new PaymentGateway.RefundApplyResult(true, "WXR1", null));

        GiftCardRefundResult result = service.refund(ORDER_NO, USER_ID, "不需要了");

        assertEquals(new GiftCardRefundResult(
                "GR202609260001", AMOUNT, "REFUNDING"), result);
        verify(orderPort, never()).refundFail(anyString(), anyString(), anyString());

        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        verify(paymentMapper).update(captor.capture(), any(Wrapper.class));
        assertEquals("REFUNDING", captor.getValue().getStandardStatus());
        assertEquals("REFUNDING", captor.getValue().getThirdStatus());
    }

    @Test
    void yeepayGiftCardRefundUsesOriginalPaymentChannelWhenDefaultIsWechat() {
        Payment stored = payment();
        stored.setChannel("YEEPAY");
        stored.setFundMerchantNo("original-yeepay-merchant");
        PaymentGateway wxpay = mock(PaymentGateway.class);
        when(wxpay.channel()).thenReturn("WXPAY");
        when(paymentGateway.channel()).thenReturn("YEEPAY");
        when(paymentGateway.fundMerchantNo()).thenReturn(stored.getFundMerchantNo());
        service = new GiftCardRefundService(orderPort,
                new PaymentGatewayResolver(java.util.List.of(wxpay, paymentGateway), "wxpay", "yeepay"),
                paymentMapper, alertChannel, tx);
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(orderPort.refundBegin(ORDER_NO, "refund"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));
        when(paymentGateway.refund(ORDER_NO, "GR202609260001", AMOUNT, "refund"))
                .thenReturn(new PaymentGateway.RefundApplyResult(true, "YP-REFUND", null));

        assertEquals("REFUNDING", service.refund(ORDER_NO, USER_ID, "refund").status());
        verify(paymentGateway).refund(ORDER_NO, "GR202609260001", AMOUNT, "refund");
        verify(wxpay, never()).refund(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void yeepayExplicitRejectionPreservesOriginalRefundNumberForVerifiedQuery() {
        Payment stored = payment();
        stored.setChannel("YEEPAY");
        stored.setFundMerchantNo("original-yeepay-merchant");
        when(paymentGateway.channel()).thenReturn("YEEPAY");
        when(paymentGateway.fundMerchantNo()).thenReturn(stored.getFundMerchantNo());
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(gatewayResolver.forPayment(stored)).thenReturn(paymentGateway);
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(orderPort.refundBegin(ORDER_NO, "refund"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));
        when(paymentGateway.refund(ORDER_NO, "GR202609260001", AMOUNT, "refund"))
                .thenReturn(new PaymentGateway.RefundApplyResult(false, null, "渠道明确拒绝"));

        assertThrows(BusinessException.class, () -> service.refund(ORDER_NO, USER_ID, "refund"));
        verify(orderPort, never()).refundFail(anyString(), anyString(), anyString());
        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        verify(paymentMapper).update(captor.capture(), any(Wrapper.class));
        assertEquals("REFUNDING", captor.getValue().getStandardStatus());
    }

    @Test
    void historicalWechatRefundKeepsOriginalRouteAfterYeepaySwitch() {
        Payment stored = payment();
        stored.setFundMerchantNo(null);
        PaymentGateway yeepay = mock(PaymentGateway.class);
        when(yeepay.channel()).thenReturn("YEEPAY");
        service = new GiftCardRefundService(orderPort,
                new PaymentGatewayResolver(List.of(paymentGateway, yeepay), "yeepay", "yeepay"),
                paymentMapper, alertChannel, tx);
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(paymentGateway.queryOrder(ORDER_NO)).thenReturn(new PaymentGateway.PaymentQueryResult(
                "SUCCESS", null, stored.getTransactionId(), AMOUNT, ORDER_NO, "CNY", "original-wx-merchant", "app", "payer"));
        when(orderPort.refundBegin(ORDER_NO, "refund"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));
        when(paymentGateway.refund(ORDER_NO, "GR202609260001", AMOUNT, "refund"))
                .thenReturn(new PaymentGateway.RefundApplyResult(true, "WX-REFUND", null));

        assertEquals("REFUNDING", service.refund(ORDER_NO, USER_ID, "refund").status());
        assertEquals("original-wx-merchant", stored.getFundMerchantNo());
        verify(paymentGateway).refund(ORDER_NO, "GR202609260001", AMOUNT, "refund");
        verify(yeepay, never()).refund(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void missingHistoricalWechatMerchantRequiresMatchingOriginalQueryBeforeRefundBegin() {
        Payment stored = payment();
        stored.setFundMerchantNo(null);
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(paymentGateway.queryOrder(ORDER_NO)).thenReturn(new PaymentGateway.PaymentQueryResult(
                "SUCCESS", null, "wrong-transaction", AMOUNT, ORDER_NO, "CNY", "original-wx-merchant", "app", "payer"));

        assertThrows(BusinessException.class, () -> service.refund(ORDER_NO, USER_ID, "refund"));
        verify(orderPort, never()).refundBegin(anyString(), anyString());
        verify(paymentGateway, never()).refund(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void synchronousGatewayFailureRestoresOrderAndThrows() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(payment()));
        when(gatewayResolver.isMockChannel()).thenReturn(false);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(orderPort.refundBegin(ORDER_NO, "不需要了"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));
        when(paymentGateway.refund(
                ORDER_NO, "GR202609260001", AMOUNT, "不需要了"))
                .thenReturn(new PaymentGateway.RefundApplyResult(false, null, "签名错误"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.ERROR, ex.getCode());
        verify(orderPort).refundFail(
                ORDER_NO, "GR202609260001", "签名错误");

        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        verify(paymentMapper, times(2)).update(captor.capture(), any(Wrapper.class));
        Payment last = captor.getAllValues().get(1);
        assertEquals("PAID", last.getStandardStatus());
        assertEquals("SUCCESS", last.getThirdStatus());
        verify(alertChannel, never()).send(any(), anyString(), anyString(), anyString());
    }

    @Test
    void unknownGatewayFailureKeepsRefundingAndAlerts() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(payment()));
        when(gatewayResolver.isMockChannel()).thenReturn(false);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(orderPort.refundBegin(ORDER_NO, "不需要了"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));
        when(paymentGateway.refund(
                ORDER_NO, "GR202609260001", AMOUNT, "不需要了"))
                .thenThrow(new RuntimeException("gateway timeout"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.ERROR, ex.getCode());
        assertEquals("退款受理结果未知，请稍后查询订单状态再重试", ex.getMessage());
        verify(orderPort, never()).refundFail(anyString(), anyString(), anyString());

        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        verify(paymentMapper).update(captor.capture(), any(Wrapper.class));
        assertEquals("REFUNDING", captor.getValue().getStandardStatus());
        assertEquals("REFUNDING", captor.getValue().getThirdStatus());
        verify(alertChannel).send(
                eq(AlertChannel.Level.CRITICAL), anyString(), anyString(), eq(ORDER_NO));
    }

    @Test
    void unknownGatewayResultKeepsOrderAndPaymentRefundingInsteadOfRestoringCard() {
        assertUndeterminedRefundKeepsFundsLocked(
                new PaymentGateway.RefundApplyResult(false, null, "退款结果待查证", true));
    }

    @Test
    void nullGatewayResultKeepsOrderAndPaymentRefundingInsteadOfRestoringCard() {
        assertUndeterminedRefundKeepsFundsLocked(null);
    }

    private void assertUndeterminedRefundKeepsFundsLocked(PaymentGateway.RefundApplyResult gatewayResult) {
        GiftCardOrderPort.GiftCardOrderView order = refundableOrder();
        Payment storedPayment = payment();
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(order);
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(storedPayment));
        when(gatewayResolver.isMockChannel()).thenReturn(false);
        when(gatewayResolver.active()).thenReturn(paymentGateway);
        when(orderPort.refundBegin(ORDER_NO, "不需要了")).thenAnswer(invocation -> {
            order.setStatus("REFUNDING");
            return new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING");
        });
        doAnswer(invocation -> {
            order.setStatus("PAID");
            return null;
        }).when(orderPort).refundFail(anyString(), anyString(), anyString());
        when(paymentMapper.update(any(Payment.class), any(Wrapper.class))).thenAnswer(invocation -> {
            Payment patch = invocation.getArgument(0);
            storedPayment.setStandardStatus(patch.getStandardStatus());
            storedPayment.setThirdStatus(patch.getThirdStatus());
            return 1;
        });
        when(paymentGateway.refund(ORDER_NO, "GR202609260001", AMOUNT, "不需要了"))
                .thenReturn(gatewayResult);

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals("REFUNDING", order.getStatus(), "未确认退款结果时不能恢复可核销的礼品卡");
        assertEquals("REFUNDING", storedPayment.getStandardStatus());
        assertEquals("REFUNDING", storedPayment.getThirdStatus());
        assertEquals("退款受理结果未知，请稍后查询订单状态再重试", error.getMessage());
        verify(orderPort, never()).refundFail(anyString(), anyString(), anyString());
        verify(alertChannel).send(eq(AlertChannel.Level.CRITICAL), anyString(), anyString(), eq(ORDER_NO));
    }

    @Test
    void mockRefundCompletesImmediatelyAndMarksPaymentRefunded() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        Payment mockPayment = payment();
        mockPayment.setChannel("MOCK");
        mockPayment.setFundMerchantNo(null);
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(mockPayment));
        when(paymentGateway.channel()).thenReturn("MOCK");
        when(gatewayResolver.isMockChannel()).thenReturn(true);
        when(orderPort.refundBegin(ORDER_NO, "不需要了"))
                .thenReturn(new GiftCardRefundResult("GR202609260001", AMOUNT, "REFUNDING"));

        GiftCardRefundResult result = service.refund(ORDER_NO, USER_ID, "不需要了");

        assertEquals("SUCCESS", result.status());
        verify(orderPort).refundConfirm(ORDER_NO, "GR202609260001", null);
        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        verify(paymentMapper, times(2)).update(captor.capture(), any(Wrapper.class));
        Payment last = captor.getAllValues().get(1);
        assertEquals("REFUNDED", last.getStandardStatus());
        assertEquals("REFUND", last.getThirdStatus());
    }

    @Test
    void refundCallbackSynchronizesVerifiedSuccessAndDuplicateIsIdempotent() {
        Payment stored = payment();
        stored.setStandardStatus("REFUNDING");
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentGateway.queryRefundVerifiedAmounts(ORDER_NO, "GR202609260001", AMOUNT, AMOUNT)).thenReturn("SUCCESS");
        service.onRefundResult(ORDER_NO, "GR202609260001", true, "WXR1", null);

        ArgumentCaptor<Payment> success = ArgumentCaptor.forClass(Payment.class);
        verify(paymentMapper).update(success.capture(), any(Wrapper.class));
        assertEquals("REFUNDED", success.getValue().getStandardStatus());
        assertEquals("REFUND", success.getValue().getThirdStatus());
        verify(orderPort).refundConfirm(ORDER_NO, "GR202609260001", "WXR1");

        when(orderPort.findRefund(ORDER_NO, "GR202609260001")).thenReturn(
                new GiftCardOrderPort.RefundView(1L, ORDER_NO, "GR202609260001", AMOUNT, "SUCCESS", true));
        service.onRefundResult(ORDER_NO, "GR202609260001", true, "WXR1", null);
        verify(orderPort, times(1)).refundConfirm(anyString(), anyString(), anyString());
        verify(paymentMapper, times(1)).update(any(Payment.class), any(Wrapper.class));
    }

    @Test
    void lateFailureForOlderAttemptCannotReleaseNewRefund() {
        Payment stored = payment();
        stored.setStandardStatus("REFUNDING");
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(orderPort.findRefund(ORDER_NO, "GR202609260001")).thenReturn(
                new GiftCardOrderPort.RefundView(1L, ORDER_NO, "GR202609260001", AMOUNT, "FAILED", false));
        when(paymentGateway.queryRefundVerifiedAmounts(ORDER_NO, "GR202609260001", AMOUNT, AMOUNT)).thenReturn("CLOSED");
        service.onRefundResult(ORDER_NO, "GR202609260001", false, null, "CLOSED");

        assertEquals("REFUNDING", stored.getStandardStatus());
        verify(orderPort, never()).refundFail(anyString(), anyString(), anyString());
        verify(paymentMapper, never()).update(any(Payment.class), any(Wrapper.class));
    }

    @Test
    void yeepayNotificationMustAgreeWithOriginalPaymentAndRefundEvidence() {
        Payment stored = payment();
        stored.setChannel("YEEPAY");
        stored.setFundMerchantNo("original-yeepay-merchant");
        stored.setStandardStatus("REFUNDING");
        when(paymentGateway.channel()).thenReturn("YEEPAY");
        when(paymentGateway.fundMerchantNo()).thenReturn(stored.getFundMerchantNo());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        assertThrows(BusinessException.class,
                () -> service.reconcileRefundNotification(ORDER_NO, "GR202609260001", "WXPAY", "WRONG"));
        when(orderPort.findRefund(ORDER_NO, "GR202609260001")).thenReturn(
                new GiftCardOrderPort.RefundView(1L, ORDER_NO, "GR202609260001", AMOUNT + 1, "REFUNDING", true));
        assertThrows(BusinessException.class,
                () -> service.reconcileRefundNotification(ORDER_NO, "GR202609260001", "YEEPAY", "YP"));
        verify(paymentGateway, never()).queryRefundVerifiedAmounts(anyString(), anyString(), anyLong(), anyLong());
        verify(orderPort, never()).refundConfirm(anyString(), anyString(), any());
    }

    @Test
    void reconciliationWithoutNotificationChecksOriginalYeepayRefundAndConverges() {
        Payment stored = payment();
        stored.setChannel("YEEPAY");
        stored.setFundMerchantNo("original-yeepay-merchant");
        stored.setStandardStatus("REFUNDING");
        when(paymentGateway.channel()).thenReturn("YEEPAY");
        when(paymentGateway.fundMerchantNo()).thenReturn(stored.getFundMerchantNo());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(stored));
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        var refund = new GiftCardOrderPort.RefundView(1L, ORDER_NO, "GR202609260001", AMOUNT, "REFUNDING", true);
        when(orderPort.refundsToReconcile(0L)).thenReturn(List.of(refund));
        when(paymentGateway.queryRefundVerifiedAmounts(ORDER_NO, refund.refundNo(), AMOUNT, AMOUNT)).thenReturn("SUCCESS");
        service.reconcileRefunds();

        assertEquals("REFUNDED", stored.getStandardStatus());
        verify(orderPort).refundConfirm(ORDER_NO, refund.refundNo(), null);
        verify(paymentGateway, never()).refund(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void missingPaymentRecordBlocksRefundBeforeRemoteStateChange() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verify(orderPort, never()).refundBegin(anyString(), anyString());
    }

    @Test
    void paymentMustBePaidBeforeRefund() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        Payment payment = payment();
        payment.setStandardStatus("PAYING");
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(payment));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verify(orderPort, never()).refundBegin(anyString(), anyString());
    }

    @Test
    void paymentAmountMustMatchOrderBeforeRefund() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        Payment payment = payment();
        payment.setAmount(AMOUNT + 1);
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(payment));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verify(orderPort, never()).refundBegin(anyString(), anyString());
    }

    @Test
    void paymentTransactionMustMatchOrderBeforeRefund() {
        when(orderPort.findByOrderNo(ORDER_NO)).thenReturn(refundableOrder());
        Payment payment = payment();
        payment.setTransactionId("WX-TRANSACTION-OTHER");
        when(paymentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(payment));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.refund(ORDER_NO, USER_ID, "不需要了"));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verify(orderPort, never()).refundBegin(anyString(), anyString());
    }

    private GiftCardOrderPort.GiftCardOrderView refundableOrder() {
        GiftCardOrderPort.GiftCardOrderView order = new GiftCardOrderPort.GiftCardOrderView();
        order.setOrderNo(ORDER_NO);
        order.setUserId(USER_ID);
        order.setAmount(AMOUNT);
        order.setPayStatus("PAID");
        order.setStatus("PAID");
        order.setVerifyStatus("UNVERIFIED");
        order.setTransactionId("WX-TRANSACTION-1");
        return order;
    }

    private Payment payment() {
        Payment payment = new Payment();
        payment.setId(11L);
        payment.setBizType(Payment.BIZ_GIFT_CARD);
        payment.setChannel("WXPAY");
        payment.setFundMerchantNo("original-wx-merchant");
        payment.setOrderNo(ORDER_NO);
        payment.setAmount(AMOUNT);
        payment.setTransactionId("WX-TRANSACTION-1");
        payment.setStandardStatus("PAID");
        payment.setThirdStatus("SUCCESS");
        return payment;
    }
}
