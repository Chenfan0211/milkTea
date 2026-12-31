package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.JsonNode;
import com.yeepay.yop.sdk.utils.DigitalEnvelopeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import com.wuling.common.security.InternalFundsSigner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.HashMap;
import java.util.Map;

/**
 * 易宝异步通知处理。
 *
 * <p><b>解密</b>：易宝用「数字信封」加密通知报文——RSA 加密随机密钥、
 * AES 加密业务数据、SHA256 签名。自行实现极易出错（涉及 AES 附加数据、
 * URL-safe Base64、签名分段），故一律走 SDK 的
 * {@link DigitalEnvelopeUtils#decrypt}。
 *
 * <p><b>转发</b>：解密后的业务事件转发给 server 落库，
 * trade-service 不持有入驻/提现数据（它们属于 server）。
 */
@Service
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class YeepayNotifyService {

    private static final Logger log = LoggerFactory.getLogger(YeepayNotifyService.class);

    private final RestClient serverInternalRestClient;
    private String callbackSecret;
    @Value("${app.pay.callback-secret:}")
    void setCallbackSecret(String secret) { callbackSecret=secret; }
    /**
     * 支付入账服务：易宝支付回调复用与微信相同的 settlePaid 逻辑。
     *
     * <p>用 ObjectProvider 延迟注入避免与 PaymentService 的循环依赖
     * （PaymentService 依赖 PaymentGatewayResolver → YeepayPaymentGateway）。
     */
    private final org.springframework.beans.factory.ObjectProvider<
            com.wuling.trade.service.PaymentService> paymentServiceProvider;

    /**
     * 退款服务：易宝退款结果回调推进退款单终态。
     *
     * <p>同样用 ObjectProvider 延迟注入 —— RefundService 依赖
     * PaymentGatewayResolver → YeepayPaymentGateway，直接注入会形成循环依赖。
     */
    private final org.springframework.beans.factory.ObjectProvider<
            com.wuling.trade.service.RefundService> refundServiceProvider;
    private final org.springframework.beans.factory.ObjectProvider<
            com.wuling.trade.pay.giftcard.GiftCardRefundService> giftCardRefundServiceProvider;

    public YeepayNotifyService(@Qualifier("serverInternalRestClient") RestClient serverInternalRestClient,
                               org.springframework.beans.factory.ObjectProvider<
                                       com.wuling.trade.service.PaymentService> paymentServiceProvider,
                               org.springframework.beans.factory.ObjectProvider<
                                       com.wuling.trade.service.RefundService> refundServiceProvider,
                               org.springframework.beans.factory.ObjectProvider<
                                       com.wuling.trade.pay.giftcard.GiftCardRefundService> giftCardRefundServiceProvider) {
        this.serverInternalRestClient = serverInternalRestClient;
        this.paymentServiceProvider = paymentServiceProvider;
        this.refundServiceProvider = refundServiceProvider;
        this.giftCardRefundServiceProvider = giftCardRefundServiceProvider;
    }

    /**
     * 处理支付结果通知。
     *
     * <p>复用 {@code PaymentService#settlePaid} —— 与微信回调走同一套入账逻辑
     * （行锁 + 状态机 + 金额校验），只是 channelTag 不同，避免两套入账漂移。
     *
     * <p><b>金额校验是硬要求</b>：不校验金额等于允许伪造回调套现，
     * 由 {@code settlePaid} 内部完成。
     *
     * @param root      解密后的通知 JSON
     * @param plaintext 原始明文（留档排查用）
     */
    public void handlePayNotify(JsonNode root, String plaintext) {
        String orderNo = text(root, "orderId");
        String status = text(root, "status");
        String uniqueOrderNo = text(root, "uniqueOrderNo");
        if (orderNo == null || orderNo.isBlank()) {
            log.warn("易宝支付通知缺少 orderId plaintext={}", plaintext);
            return;
        }
        // 易宝支付成功状态：SUCCESS（其它如 FAIL / PROCESSING 不入账）
        if (!YeepayErrorCodes.PAY_STATUS_SUCCESS.equalsIgnoreCase(status)) {
            log.info("易宝支付通知非成功态，跳过入账 orderNo={} status={}", orderNo, status);
            return;
        }
        com.wuling.trade.service.PaymentService paymentService =
                paymentServiceProvider.getIfAvailable();
        if (paymentService == null) {
            throw new IllegalStateException("PaymentService 不可用，无法入账");
        }
        // transactionId 用易宝订单号（对应微信的 transaction_id）
        paymentService.applyGatewayCallback(orderNo, uniqueOrderNo, "YEEPAY");
        log.info("易宝支付入账完成 orderNo={} uniqueOrderNo={}", orderNo, uniqueOrderNo);
    }

    /**
     * 转发清算结果通知给 server。
     *
     * <p>server 收到后置 {@code clearing_status=SUCCESS} 并触发分账
     * （未清算时被门禁拦下的记录此时可以走了）。
     */
    public void forwardClearingNotify(JsonNode root, String plaintext) {
        String orderNo = text(root, "orderId");
        String status = text(root, "status");
        if (orderNo == null || orderNo.isBlank()) {
            log.warn("易宝清算通知缺少 orderId plaintext={}", plaintext);
            return;
        }
        Map<String, Object> body = new HashMap<>();
        body.put("orderNo", orderNo);
        body.put("status", nvl(status));
        body.put("ypSettleAmount", nvl(text(root, "ypSettleAmount")));
        body.put("unSplitAmount", nvl(text(root, "unSplitAmount")));
        try {
            forwardSigned("/internal/yeepay/clearing-notify",body);
            log.info("已转发清算通知 orderNo={} status={} ypSettleAmount={}",
                    orderNo, status, body.get("ypSettleAmount"));
        } catch (Exception e) {
            // 转发失败时抛出让 controller 回 FAIL，易宝会重试
            throw new IllegalStateException("转发清算通知失败：" + e.getMessage(), e);
        }
    }

    /**
     * 解密数字信封。
     *
     * @param response 易宝下发的 {@code response} 参数
     * @param appKey   {@code customerIdentification}（用于选择私钥）
     * @return 业务明文（JSON 字符串）
     */
    public String decrypt(String response, String appKey) {
        if (response == null || response.isBlank()) {
            throw new IllegalArgumentException("通知报文为空");
        }
        String plaintext = (appKey == null || appKey.isBlank())
                ? DigitalEnvelopeUtils.decrypt(response, "RSA2048")
                : DigitalEnvelopeUtils.decrypt(response, appKey, "RSA2048");
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalStateException("通知解密结果为空");
        }
        return plaintext;
    }

    /**
     * 转发入网结果通知给 server。
     *
     * <p>字段映射：易宝 {@code applicationStatus} 直接落库，
     * {@code signUrl} 即电子签章地址（经营者签署用）。
     */
    public void forwardMerchantNotify(JsonNode root, String raw) {
        String requestNo = text(root, "requestNo");
        if (requestNo == null) {
            log.warn("入网通知缺少 requestNo");
            return;
        }
        Map<String, Object> body = new HashMap<>();
        body.put("requestNo", requestNo);
        body.put("applicationStatus", nvl(text(root, "applicationStatus")));
        body.put("merchantNo", nvl(text(root, "merchantNo")));
        body.put("signUrl", nvl(text(root, "signUrl")));
        body.put("rejectReason", nvl(first(text(root, "auditOpinion"), text(root, "rejectReason"))));
        // 原文留档供排查；截断避免超长
        body.put("raw", raw != null && raw.length() > 4000 ? raw.substring(0, 4000) : nvl(raw));
        try {
            forwardSigned("/internal/yeepay/onboard-notify",body);
            log.info("已转发行入网通知 requestNo={} status={}",
                    requestNo, body.get("applicationStatus"));
        } catch (Exception e) {
            // 转发失败时抛出让 controller 回 FAIL，易宝会重试
            throw new IllegalStateException("转发入网通知失败：" + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private void forwardSigned(String path,Map<String,Object> body) {
        var proof=InternalFundsSigner.sign(callbackSecret,path,body);
        Map<String,Object> result=serverInternalRestClient.post().uri(path)
                .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature())
                .body(body).retrieve().body(Map.class);
        if (!InternalFundsSigner.verifyResponse(callbackSecret,path,proof.signature(),result) || !Boolean.TRUE.equals(result.get("ok"))) {
            throw new IllegalStateException("易宝内部通知确认结果未核实");
        }
    }

    /**
     * 处理退款结果通知。
     *
     * <p><b>为什么必须转发到 RefundService</b>：易宝退款是异步的，
     * 退款单创建后停在 REFUNDING，最终状态完全依赖本回调。
     * 若本回调缺失（控制器无该端点 / 网关路由缺失），退款单会永久卡在
     * REFUNDING，用户侧看到「退款中」永远不结束。
     *
     * <p><b>幂等</b>：{@code RefundService#onRefundResult} 内部先加订单行锁
     * 再判断终态，重复通知会被识别为「已处理」直接跳过。
     *
     * <p><b>业务号对齐</b>：请求时用 {@code refundRequestId=refundNo}（见
     * {@code YeepayPaymentGateway#refund}），因此回调里的
     * {@code refundRequestId} 就是本地 refundNo，可直接用于定位退款单。
     */
    public void handleRefundNotify(JsonNode root, String plaintext) {
        String refundNo = first(text(root, "refundRequestId"), text(root, "uniqueRefundNo"));
        String status = first(text(root, "status"), text(root, "refundStatus"));
        String uniqueRefundNo = text(root, "uniqueRefundNo");
        if (refundNo == null || refundNo.isBlank()) {
            log.warn("易宝退款通知缺少 refundRequestId plaintext={}", plaintext);
            return;
        }
        // 易宝退款状态：SUCCESS 成功；FAILED/ABNORMAL/CLOSED 失败；PROCESSING 处理中不入终态
        boolean success = YeepayErrorCodes.REFUND_STATUS_SUCCESS.equalsIgnoreCase(status);
        boolean finalFailed = YeepayErrorCodes.isRefundFinalFailure(status);
        if (!success && !finalFailed) {
            log.info("易宝退款通知非终态，保持退款中 refundNo={} status={}", refundNo, status);
            return;
        }
        if (com.wuling.trade.pay.promotion.PromotionPaymentService.isRefund(refundNo)) {
            com.wuling.trade.service.PaymentService payments = paymentServiceProvider.getIfAvailable();
            if (payments == null) throw new IllegalStateException("PaymentService 不可用");
            payments.promotionRefundResult(text(root,"orderId"),refundNo,"YEEPAY");
            return;
        }
        if (refundNo.startsWith("GR")) {
            if (!refundNo.equals(text(root, "refundRequestId"))) throw new IllegalArgumentException("礼品卡退款通知缺少原请求号");
            var giftCardRefunds = giftCardRefundServiceProvider.getIfAvailable();
            if (giftCardRefunds == null) throw new IllegalStateException("GiftCardRefundService 不可用");
            giftCardRefunds.reconcileRefundNotification(text(root, "orderId"), refundNo, "YEEPAY", success ? uniqueRefundNo : null);
            return;
        }
        com.wuling.trade.service.RefundService refundService =
                refundServiceProvider.getIfAvailable();
        if (refundService == null) {
            throw new IllegalStateException("RefundService 不可用，无法推进退款状态");
        }
        refundService.reconcileRefundNotification(text(root,"orderId"),refundNo,"YEEPAY");
        log.info("易宝退款通知已处理 refundNo={} status={} uniqueRefundNo={}",
                refundNo, status, uniqueRefundNo);
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private String first(String a, String b) {
        return a != null ? a : b;
    }

    private String nvl(String value) {
        return value == null ? "" : value;
    }
}
