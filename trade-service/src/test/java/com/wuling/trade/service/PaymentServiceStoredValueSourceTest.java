package com.wuling.trade.service;

import com.wuling.common.exception.BusinessException;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.pay.storedvalue.StoredValueOrderPort;
import com.wuling.trade.pay.wxpay.WxPayTransaction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaymentServiceStoredValueSourceTest {
    private final PaymentGatewayResolver channels = mock(PaymentGatewayResolver.class);
    private final PaymentMapper payments = mock(PaymentMapper.class);
    private final StoredValueOrderPort marketing = mock(StoredValueOrderPort.class);
    private final PaymentService service = new PaymentService(null, payments, null, channels, null, marketing, null, null, null, null, null);

    @Test
    void yeepayCallbackQueriesAmountBeforeRecordingVerifiedRechargeSource() {
        PaymentGateway gateway = mock(PaymentGateway.class);
        when(channels.forChannel("YEEPAY")).thenReturn(gateway);
        when(gateway.queryOrder("CZ001")).thenReturn(new PaymentGateway.PaymentQueryResult("SUCCESS", null, "TX1", 100L,
                "CZ001", "CNY", "MERCHANT", null, "OPENID"));
        when(marketing.findByOrderNo("CZ001")).thenReturn(order("UNPAID"));
        var previous=payment("YEEPAY");
        when(payments.selectOne(any())).thenReturn(previous);
        when(channels.forPayment(previous)).thenReturn(gateway);
        service.applyGatewayCallback("CZ001", "TX1", "YEEPAY");
        verify(marketing).markPaid("CZ001", "TX1", "OPENID", 100L, "YEEPAY", "MERCHANT");
        verify(payments).updateById(argThat((Payment p) -> "PAID".equals(p.getStandardStatus()) && "TX1".equals(p.getTransactionId())));
    }

    @Test
    void forgedOrWrongAmountNotificationCannotCreateSourceLots() {
        when(marketing.findByOrderNo("CZ001")).thenReturn(order("UNPAID"));
        WxPayTransaction wx = new WxPayTransaction();
        wx.setOutTradeNo("CZ001"); wx.setTransactionId("TX"); wx.setTotalAmount(200L);
        assertThrows(BusinessException.class, () -> service.handleStoredValueCallback(wx));
        verify(marketing, never()).markPaid(any(), any(), any(), any(), any(), any());
    }

    @Test
    void storedValueCallbackRequiresVerifiedMerchantToCreditNewBalance() {
        when(marketing.findByOrderNo("CZ001")).thenReturn(order("UNPAID"));
        WxPayTransaction wx=new WxPayTransaction();
        wx.setOutTradeNo("CZ001"); wx.setTransactionId("TX1"); wx.setTotalAmount(100L);
        assertThrows(BusinessException.class,()->service.handleStoredValueCallback(wx));
        verify(marketing,never()).markPaid(any(),any(),any(),any(),any(),any());
    }

    @Test
    void delayedUnpaidQueryCannotOverwriteCommittedStoredValueCallback() {
        Payment previous=payment("WXPAY"), paid=payment("WXPAY");
        previous.setBizType(Payment.BIZ_STORED_VALUE); previous.setStandardStatus("PAYING");
        paid.setBizType(Payment.BIZ_STORED_VALUE); paid.setStandardStatus("PAID");
        when(payments.selectById(1L)).thenReturn(previous);
        when(payments.selectByIdForUpdate(1L)).thenReturn(paid);
        PaymentGateway gateway=mock(PaymentGateway.class);
        when(channels.forPayment(paid)).thenReturn(gateway);
        when(gateway.queryOrder("CZ001")).thenReturn(new PaymentGateway.PaymentQueryResult("NOTPAY",null,null,null,"CZ001","CNY","MERCHANT",null,null));
        service.reconcilePayment(1L);
        verify(payments,never()).updateById(any(Payment.class));
    }

    private static StoredValueOrderPort.StoredValueOrderView order(String status) {
        var order = new StoredValueOrderPort.StoredValueOrderView();
        order.setOrderNo("CZ001"); order.setAmount(100L); order.setPayStatus(status);
        return order;
    }

    private static Payment payment(String channel) {
        var payment = new Payment();
        payment.setId(1L); payment.setChannel(channel); payment.setOrderNo("CZ001"); payment.setAmount(100L);
        return payment;
    }
}
