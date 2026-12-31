package com.wuling.trade.service;

import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/** 仅核对历史已付订单的原收款证据及旧状态格式。 */
@Service
public class HistoricalPaymentMerchantReconcileService {
    private static final Logger log = LoggerFactory.getLogger(HistoricalPaymentMerchantReconcileService.class);
    private final PaymentMapper mapper;
    private final PaymentGatewayResolver gateways;
    private long afterId;

    public HistoricalPaymentMerchantReconcileService(PaymentMapper mapper, PaymentGatewayResolver gateways) {
        this.mapper = mapper;
        this.gateways = gateways;
    }

    public synchronized int sweep(int batchSize) {
        int limit = Math.max(1, batchSize);
        List<Payment> batch = mapper.selectHistoricalPaidWithoutMerchant(afterId, limit);
        if (batch.isEmpty() && afterId != 0) {
            afterId = 0;
            batch = mapper.selectHistoricalPaidWithoutMerchant(afterId, limit);
        }
        int repaired = 0;
        for (Payment payment : batch) {
            afterId = payment.getId();
            try {
                if (reconcile(payment)) repaired++;
            } catch (RuntimeException failure) {
                log.warn("历史已付支付原商编未核实 paymentId={}", payment.getId());
            }
        }
        return repaired;
    }

    boolean reconcile(Payment payment) {
        if (payment == null || payment.getId() == null || !StringUtils.hasText(payment.getOrderNo())
                || !StringUtils.hasText(payment.getTransactionId()) || payment.getAmount() == null || payment.getAmount() <= 0
                || !("WXPAY".equalsIgnoreCase(payment.getChannel()) || "YEEPAY".equalsIgnoreCase(payment.getChannel()))) return false;
        boolean legacySuccess = Payment.BIZ_ORDER.equals(payment.getBizType()) && "SUCCESS".equals(payment.getStandardStatus());
        if (!legacySuccess && (!"PAID".equals(payment.getStandardStatus()) || StringUtils.hasText(payment.getFundMerchantNo()))) return false;

        PaymentGateway gateway = gateways.forPayment(payment);
        String merchantNo = gateway.fundMerchantNo();
        if (!payment.getChannel().equalsIgnoreCase(gateway.channel()) || !StringUtils.hasText(merchantNo)
                || (StringUtils.hasText(payment.getFundMerchantNo()) && !payment.getFundMerchantNo().equals(merchantNo))) return false;
        PaymentGateway.PaymentQueryResult proof = gateway.queryOrder(payment.getOrderNo());
        if (proof == null || !"SUCCESS".equalsIgnoreCase(proof.tradeState()) || !"CNY".equals(proof.currency())
                || !payment.getOrderNo().equals(proof.outTradeNo()) || !payment.getTransactionId().equals(proof.transactionId())
                || !payment.getAmount().equals(proof.totalAmount()) || !merchantNo.equals(proof.mchId())
                || (StringUtils.hasText(payment.getPayerOpenid()) && !payment.getPayerOpenid().equals(proof.payerOpenid()))) return false;

        // 旧 SUCCESS 规范化另需在同一 SQL 核对本地订单、原始渠道及退款/重复支付冲突。
        if (legacySuccess) return mapper.normalizeLegacyPaidEvidence(payment, payment.getChannel().toUpperCase(java.util.Locale.ROOT), merchantNo) == 1;
        // 标准 PAID 仅补商编，查询期间原资金信息变化则不写入。
        return mapper.backfillHistoricalMerchant(payment, merchantNo) == 1;
    }
}
