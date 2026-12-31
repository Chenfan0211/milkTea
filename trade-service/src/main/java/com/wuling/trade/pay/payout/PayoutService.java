package com.wuling.trade.pay.payout;

import com.wuling.trade.port.UserQueryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 出款业务编排（提现 → 微信商家转账 / 易宝自助结算）。
 *
 * <p>职责：把「提现单 + 收款方信息」翻译成通道能识别的 {@link PayoutGateway.PayeeRef}
 * → 调出款通道 → 返回受理结果。状态收敛（PAID / FAILED / 解冻）由调用方 server 负责，
 * 本服务只负责「发起出款」这一动作。
 *
 * <p><b>微信通道的 openid 来源</b>：服务端按 userId 查得，<b>绝不接受前端传入</b>
 * （前端可伪造他人 openid 造成顶号打款）。易宝通道的子商户号与结算卡 ID
 * 由 server 侧按 subjectId 查得后随请求下发。
 *
 * <p><b>fail-closed</b>：openid 缺失、金额非法、受理失败均返回明确失败信号，
 * 由 server 侧解冻，绝不静默成功。
 */
@Service
public class PayoutService {

    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

    private final PayoutGatewayResolver gatewayResolver;
    private final UserQueryPort userQueryPort;
    @org.springframework.beans.factory.annotation.Value("${app.pay.callback-secret:}")
    private String payoutProofSecret;

    public PayoutService(PayoutGatewayResolver gatewayResolver,
                         UserQueryPort userQueryPort) {
        this.gatewayResolver = gatewayResolver;
        this.userQueryPort = userQueryPort;
    }

    /** 当前通道是否即时到账（mock=true / wxpay、yeepay=false）。 */
    public boolean isImmediateChannel() {
        return gatewayResolver.active().isImmediate();
    }

    public boolean isImmediateChannel(String channel) {
        PayoutGateway gateway = gatewayResolver.resolve(channel);
        return gateway != null && gateway.isImmediate();
    }

    public String activeChannel() {
        return gatewayResolver.activeChannel();
    }

    /**
     * 发起提现出款（受理）——微信通道，收款方 openid 由本服务按 userId 查得。
     *
     * @param withdrawNo 提现单号（作为微信 out_detail_no，全局唯一，保证幂等）
     * @param amountFen  金额（分）
     * @param userId     申请人（用于查 openid）
     * @param remark     转账备注
     * @return 受理结果（accepted / batchNo / failReason）
     */
    public PayoutGateway.PayoutResult applyWx(String withdrawNo, long amountFen,
                                              Long userId, String remark) {
        return applyWx(withdrawNo, amountFen, userId, remark, gatewayResolver.activeChannel());
    }

    public PayoutGateway.PayoutResult applyWx(String withdrawNo, long amountFen,
                                              Long userId, String remark, String channel) {
        return applyWx(withdrawNo, amountFen, userId, remark, channel, null);
    }

    public PayoutGateway.PayoutResult applyWx(String withdrawNo,long amountFen,Long userId,String remark,String channel,String merchant) {
        return applyWx(withdrawNo,amountFen,userId,remark,channel,merchant,null,null);
    }

    public PayoutGateway.PayoutResult applyWx(String withdrawNo,long amountFen,Long userId,String remark,String channel,String merchant,String expectedFingerprint,String expectedAppId) {
        String openid = userQueryPort.findOpenid(userId);
        if (openid == null) {
            log.warn("提现出款：openid 缺失 withdrawNo={} userId={}", withdrawNo, userId);
            return new PayoutGateway.PayoutResult(false, null, "收款账户信息缺失，请重新登录后再试");
        }
        if ("WXPAY".equalsIgnoreCase(channel)) {
            String actual=com.wuling.common.security.PayoutCardFingerprint.ofOpenid(expectedAppId,openid,payoutProofSecret);
            if (actual==null || !actual.equals(expectedFingerprint)) return new PayoutGateway.PayoutResult(false,null,"微信收款账号或应用已变更，须重新申请提现");
        }
        return apply(withdrawNo, amountFen,
                new PayoutGateway.PayeeRef(userId, channel, openid, merchant, null,null,null,expectedAppId,null), remark);
    }

    /**
     * 发起提现出款（受理）——通用入口，收款方由调用方（server）下发。
     *
     * <p>易宝通道走这里：server 按 subjectId 查出子商户号与结算卡 ID 后传入。
     *
     * @param withdrawNo 提现单号
     * @param amountFen  金额（分）
     * @param payee      收款方引用
     * @param remark     转账备注
     */
    public PayoutGateway.PayoutResult apply(String withdrawNo, long amountFen,
                                            PayoutGateway.PayeeRef payee, String remark) {
        if (payee == null) {
            return new PayoutGateway.PayoutResult(false, null, "收款方信息缺失");
        }
        PayoutGateway gateway = gatewayResolver.resolve(payee.channel());
        if (gateway == null || !gatewayResolver.availableChannels().contains(gateway.channel())) {
            return new PayoutGateway.PayoutResult(false, null, "原出款渠道未启用，请恢复该渠道后处理");
        }
        PayoutGateway.PayoutResult result = gateway.transfer(withdrawNo, amountFen, payee, remark);
        log.info("提现出款受理 withdrawNo={} channel={} accepted={}",
                withdrawNo, gateway.channel(), result.accepted());
        return result;
    }

    /**
     * 主动查询出款结果（补偿回调丢失）。
     *
     * @param withdrawNo       提现单号
     * @param yeepayMerchantNo 易宝子商户编号（微信通道可传 null）
     */
    public PayoutGateway.PayoutQueryResult query(String withdrawNo, String yeepayMerchantNo) {
        return query(withdrawNo, yeepayMerchantNo, null);
    }

    public PayoutGateway.PayoutQueryResult query(String withdrawNo, String yeepayMerchantNo, String channel) {
        return query(withdrawNo,yeepayMerchantNo,channel,null);
    }

    public PayoutGateway.PayoutQueryResult query(String withdrawNo,String yeepayMerchantNo,String channel,String originalParentMerchantNo) {
        return query(withdrawNo,yeepayMerchantNo,channel,originalParentMerchantNo,null,null);
    }

    public PayoutGateway.PayoutQueryResult query(String withdrawNo,String yeepayMerchantNo,String channel,String originalParentMerchantNo,String wxAppId,String wxOpenidFingerprint) {
        PayoutGateway gateway = gatewayResolver.resolve(channel);
        if (gateway==null) return null;
        if ("MOCK".equals(gateway.channel()) && !gatewayResolver.availableChannels().contains("MOCK")) return null;
        if ("WXPAY".equals(gateway.channel())) {
            if (wxAppId==null || wxAppId.isBlank() || wxOpenidFingerprint==null || wxOpenidFingerprint.isBlank()) return null;
            return gateway.query(withdrawNo,yeepayMerchantNo,originalParentMerchantNo,wxAppId,wxOpenidFingerprint);
        }
        return originalParentMerchantNo==null ? gateway.query(withdrawNo,yeepayMerchantNo):gateway.query(withdrawNo,yeepayMerchantNo,originalParentMerchantNo);
    }
    public boolean verifyPayee(PayoutGateway.PayeeRef payee) {
        PayoutGateway gateway = gatewayResolver.resolve(payee.channel());
        return gateway != null && gateway.verifyPayee(payee);
    }

    public java.util.Set<String> availableChannels() { return gatewayResolver.availableChannels(); }
}
