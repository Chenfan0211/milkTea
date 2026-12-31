package com.wuling.trade.service;

import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class HistoricalPaymentMerchantReconcileServiceTest {
    private final PaymentMapper mapper = mock(PaymentMapper.class);
    private final PaymentGatewayResolver gateways = mock(PaymentGatewayResolver.class);
    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final HistoricalPaymentMerchantReconcileService service = new HistoricalPaymentMerchantReconcileService(mapper, gateways);
    private Payment payment;

    @BeforeEach
    void setup() {
        payment = new Payment();
        payment.setId(7L);
        payment.setOrderNo("ORDER-1");
        payment.setChannel("WXPAY");
        payment.setAmount(100L);
        payment.setStandardStatus("PAID");
        payment.setTransactionId("TX1");
        payment.setPayerOpenid("OPEN1");
        when(gateways.forPayment(payment)).thenReturn(gateway);
        when(gateway.channel()).thenReturn("WXPAY");
        when(gateway.fundMerchantNo()).thenReturn("MERCHANT");
    }

    @Test
    void sweepBackfillsOnlyOriginalMerchantAfterVerifiedChannelQuery() {
        when(mapper.selectHistoricalPaidWithoutMerchant(0L, 20)).thenReturn(List.of(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        when(mapper.backfillHistoricalMerchant(payment, "MERCHANT")).thenReturn(1);

        assertEquals(1, service.sweep(20));
        verify(gateway).queryOrder("ORDER-1");
        verify(mapper).backfillHistoricalMerchant(payment, "MERCHANT");
        verify(mapper, never()).updateById(any(Payment.class));
    }

    @Test
    void conflictingOrIncompleteChannelEvidenceNeverBackfillsMerchant() {
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "WRONG", 100L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 101L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "WRONG", "CNY", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "USD", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "CNY", "WRONG", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "CNY", "MERCHANT", null));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("NOTPAY", "TX1", 100L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(null);
        assertFalse(service.reconcile(payment));
        verify(mapper, never()).backfillHistoricalMerchant(any(), anyString());
    }

    @Test
    void historicalYeepayTradeUsesItsRecordedChannelAndCanOmitUnknownPayer() {
        payment.setChannel("YEEPAY");
        payment.setPayerOpenid(null);
        when(gateway.channel()).thenReturn("YEEPAY");
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "CNY", "MERCHANT", null));
        when(mapper.backfillHistoricalMerchant(payment, "MERCHANT")).thenReturn(1);
        assertTrue(service.reconcile(payment));
        verify(mapper).backfillHistoricalMerchant(payment, "MERCHANT");
    }

    @Test
    void verifiedLegacySuccessNormalizesChannelAndStatusOnlyThroughDedicatedCas() {
        payment.setBizType(Payment.BIZ_ORDER);
        payment.setStandardStatus("SUCCESS");
        payment.setChannel("wxpay");
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        when(mapper.normalizeLegacyPaidEvidence(payment, "WXPAY", "MERCHANT")).thenReturn(1);

        assertTrue(service.reconcile(payment));
        verify(mapper).normalizeLegacyPaidEvidence(payment, "WXPAY", "MERCHANT");
        verify(mapper, never()).backfillHistoricalMerchant(any(), anyString());
        verify(mapper, never()).updateById(any(Payment.class));
        assertEquals("SUCCESS", payment.getStandardStatus());
        assertEquals("wxpay", payment.getChannel());
        assertEquals(100L, payment.getAmount());
    }

    @Test
    void legacyStatusIsPreservedWhenLocalConflictOrRefundPreventsAtomicUpdate() throws Exception {
        payment.setBizType(Payment.BIZ_ORDER);
        payment.setStandardStatus("SUCCESS");
        payment.setChannel("wxpay");
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 100L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        when(mapper.normalizeLegacyPaidEvidence(payment, "WXPAY", "MERCHANT")).thenReturn(0);

        assertFalse(service.reconcile(payment));
        assertEquals("SUCCESS", payment.getStandardStatus());
        assertEquals("wxpay", payment.getChannel());
        verify(mapper, never()).updateById(any(Payment.class));

        var update = PaymentMapper.class.getMethod("normalizeLegacyPaidEvidence", Payment.class, String.class, String.class).getAnnotation(Update.class);
        String sql = String.join(" ", update.value());
        assertTrue(sql.contains("SET p.channel=#{channel},p.standard_status='PAID',p.fund_merchant_no=#{merchantNo},p.update_time=p.update_time"));
        assertTrue(sql.contains("o.pay_status='PAID'"));
        assertTrue(sql.contains("o.paid_amount=p.amount"));
        assertTrue(sql.contains("other_payment.id IS NULL AND r.id IS NULL AND h.refund_no IS NULL"));
        assertTrue(sql.contains("r.dispatch_state IS NULL OR r.dispatch_state<>'VERIFIED_FAILED'"));
        assertTrue(sql.contains("BINARY o.order_no=BINARY p.order_no"));
        assertTrue(sql.contains("BINARY r.order_no=BINARY p.order_no"));
        assertTrue(sql.contains("BINARY h.order_no=BINARY p.order_no"));
        assertTrue(sql.contains("o.refund_status IS NULL OR o.refund_status='' OR o.refund_status='FAILED'"));
    }

    @Test
    void inconsistentLegacyEvidenceOrNonOrderSuccessNeverNormalizes() {
        payment.setBizType(Payment.BIZ_ORDER);
        payment.setStandardStatus("SUCCESS");
        payment.setChannel("wxpay");
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "WRONG", 100L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        when(gateway.queryOrder("ORDER-1")).thenReturn(query("SUCCESS", "TX1", 101L, "ORDER-1", "CNY", "MERCHANT", "OPEN1"));
        assertFalse(service.reconcile(payment));
        payment.setBizType(Payment.BIZ_GIFT_CARD);
        assertFalse(service.reconcile(payment));
        verify(mapper, never()).normalizeLegacyPaidEvidence(any(), anyString(), anyString());
    }

    @Test
    void merchantAlreadyKnownOrRefundInProgressIsNeverSelectedForQuery() {
        payment.setFundMerchantNo("OLD");
        assertFalse(service.reconcile(payment));
        payment.setFundMerchantNo(null);
        payment.setStandardStatus("REFUNDING");
        assertFalse(service.reconcile(payment));
        verify(gateway, never()).queryOrder(anyString());
        verify(mapper, never()).backfillHistoricalMerchant(any(), anyString());
    }

    @Test
    void unresolvedRowsDoNotBlockLaterBatchesAndLostAtomicUpdateDoesNotCountAsRepair() {
        Payment second = new Payment();
        second.setId(8L);
        second.setOrderNo("ORDER-2");
        second.setChannel("WXPAY");
        second.setAmount(100L);
        second.setStandardStatus("PAID");
        second.setTransactionId("TX2");
        when(gateways.forPayment(second)).thenReturn(gateway);
        when(mapper.selectHistoricalPaidWithoutMerchant(0L, 1)).thenReturn(List.of(payment));
        when(mapper.selectHistoricalPaidWithoutMerchant(7L, 1)).thenReturn(List.of(second));
        when(mapper.selectHistoricalPaidWithoutMerchant(8L, 1)).thenReturn(List.of());
        when(gateway.queryOrder("ORDER-1")).thenReturn(null);
        when(gateway.queryOrder("ORDER-2")).thenReturn(query("SUCCESS", "TX2", 100L, "ORDER-2", "CNY", "MERCHANT", null));
        when(mapper.backfillHistoricalMerchant(second, "MERCHANT")).thenReturn(0);

        assertEquals(0, service.sweep(1));
        assertEquals(0, service.sweep(1));
        verify(mapper).backfillHistoricalMerchant(second, "MERCHANT");
        assertEquals(0, service.sweep(1));
        verify(mapper, times(2)).selectHistoricalPaidWithoutMerchant(0L, 1);
        verify(mapper, never()).backfillHistoricalMerchant(payment, "MERCHANT");
    }

    @Test
    void paymentReconcileScheduleRepairsPaidEvidenceSeparatelyFromPendingOrderSettlement() {
        var pendingPayments = mock(PaymentService.class);
        var history = mock(HistoricalPaymentMerchantReconcileService.class);
        when(mapper.selectPayingBatch(0L, 20)).thenReturn(List.of());
        assertEquals(0, new PaymentReconcileJob(mapper, pendingPayments, true, 20, history).sweep());
        verify(history).sweep(20);
        verifyNoInteractions(pendingPayments);
    }

    private PaymentGateway.PaymentQueryResult query(String state, String transaction, Long amount, String order,
                                                    String currency, String merchant, String payer) {
        return new PaymentGateway.PaymentQueryResult(state, null, transaction, amount, order, currency, merchant, null, payer);
    }
}
