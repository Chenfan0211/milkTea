package com.wuling.trade.pay.payout;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.wuling.common.security.InternalFundsSigner;

import java.util.Map;

/**
 * 出款内部接口（供 server 的提现闭环调用）。
 *
 * <p><b>为什么是内部接口</b>：提现的出款动作应由 finance（server）在
 * 「审核通过」后触发，但支付/出款 SDK 在 trade-service，故由 server 经内部
 * RestClient 调本接口发起出款，server 再根据结果收敛提现状态。
 *
 * <p><b>安全约束</b>：{@code /internal/**} 不在网关路由范围，且各服务仅监听
 * 127.0.0.1，不会经公网暴露。接口只做「发起出款受理」，不落库、不改状态。
 *
 * <p><b>收款方来源</b>：
 * <ul>
 *   <li>微信通道：{@code openid} 由本服务按 userId 查得，绝不接受前端传入；</li>
 *   <li>易宝通道：{@code yeepayMerchantNo} / {@code settleCardId} 由 server
 *       按 subjectId 查库后下发（server 是这些数据的唯一属主）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/internal/payout")
public class PayoutController {

    private final PayoutService payoutService;
    @org.springframework.beans.factory.annotation.Value("${app.pay.callback-secret:}")
    private String payoutSecret;

    public PayoutController(PayoutService payoutService) {
        this.payoutService = payoutService;
    }

    /**
     * 发起提现出款（受理）。
     *
     * <p>请求体字段（按通道取用，其余忽略）：
     * {@code withdrawNo}、{@code amountFen}、{@code userId}、{@code remark}、
     * {@code subjectId}、{@code yeepayMerchantNo}、{@code settleCardId}。
     *
     * @return { accepted, immediatePaid, batchNo, failReason }
     */
    @PostMapping("/apply")
    public Map<String, Object> apply(@RequestBody Map<String, Object> body,
                                    @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                    @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/payout/apply";
        requireProof(path,body,timestamp,signature);
        String withdrawNo = requiredText(body.get("withdrawNo"));
        Long amountFen = asLong(body.get("amountFen"));
        if (amountFen==null || amountFen<=0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"提现金额无效");
        String remark = body.get("remark") == null ? null : String.valueOf(body.get("remark"));
        String channel = requiredText(body.get("channel"));

        PayoutGateway.PayoutResult result;
        if ("YEEPAY".equalsIgnoreCase(channel)) {
            // 易宝通道：收款方由 server 下发（子商户号 + 结算卡）
            Long subjectId = asLong(body.get("subjectId"));
            String merchantNo = asText(body.get("yeepayMerchantNo"));
            String settleCardId = asText(body.get("settleCardId"));
            result = payoutService.apply(withdrawNo, amountFen,
                    new PayoutGateway.PayeeRef(subjectId,"YEEPAY",null,merchantNo,settleCardId,asText(body.get("cardFingerprint")),asText(body.get("accountName")),null,asText(body.get("yeepayParentMerchantNo"))), remark);
        } else if ("WXPAY".equalsIgnoreCase(channel)) {
            // 微信通道：openid 由本服务按 userId 查得
            Long userId = asLong(body.get("userId"));
            result = payoutService.applyWx(withdrawNo, amountFen, userId, remark, "WXPAY", asText(body.get("yeepayMerchantNo")),
                    asText(body.get("wxOpenidFingerprint")),asText(body.get("wxAppId")));
        } else if ("MOCK".equalsIgnoreCase(channel)) {
            result = payoutService.apply(withdrawNo, amountFen,
                    new PayoutGateway.PayeeRef(asLong(body.get("subjectId")), "MOCK", null, null, null), remark);
        } else {
            result = new PayoutGateway.PayoutResult(false, null, "不支持的出款渠道");
        }

        return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of(
                "accepted", result.accepted(),
                "immediatePaid", payoutService.isImmediateChannel(channel) && result.accepted(),
                "channel", channel,
                "withdrawNo",withdrawNo,
                "amountFen",amountFen,
                "batchNo", result.batchNo() == null ? "" : result.batchNo(),
                "failReason", result.failReason() == null ? "" : result.failReason()));
    }

    /**
     * 主动查询出款结果（供 server 的提现补偿任务调用）。
     *
     * <p>易宝需要 {@code yeepayMerchantNo} 才能查结算记录；微信通道忽略该字段。
     *
     * @return { status, failReason, supported }，通道不支持时 status 为空串
     */
    @PostMapping("/query")
    public Map<String, Object> query(@RequestBody Map<String, Object> body,
                                    @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                    @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/payout/query";
        requireProof(path,body,timestamp,signature);
        String withdrawNo = requiredText(body.get("withdrawNo"));
        String merchantNo = body.get("yeepayMerchantNo") == null
                ? null : String.valueOf(body.get("yeepayMerchantNo"));
        String channel = requiredText(body.get("channel"));
        String parent=asText(body.get("yeepayParentMerchantNo"));
        String wxAppId=asText(body.get("wxAppId"));
        String wxFingerprint=asText(body.get("wxOpenidFingerprint"));
        PayoutGateway.PayoutQueryResult result = payoutService.query(withdrawNo, merchantNo, channel,parent,wxAppId,wxFingerprint);
        if (result == null) {
            return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of("status", "", "failReason", "", "supported", false));
        }
        Map<String, Object> response = new java.util.HashMap<>();
        response.put("status", result.status() == null ? "" : result.status());
        response.put("failReason", result.failReason() == null ? "" : result.failReason());
        response.put("supported", true);
        response.put("channel", channel);
        response.put("withdrawNo",withdrawNo);
        if (merchantNo!=null) response.put("merchantNo",merchantNo);
        if (parent!=null) response.put("parentMerchantNo",parent);
        if (wxAppId!=null) response.put("wxAppId",wxAppId);
        if (wxFingerprint!=null) response.put("wxOpenidFingerprint",wxFingerprint);
        if (result.amountFen() != null) response.put("amountFen", result.amountFen());
        if (result.actualReceivedFen() != null) response.put("actualReceivedFen", result.actualReceivedFen());
        if (result.feeFen() != null) response.put("feeFen", result.feeFen());
        if (result.providerSettlementNo() != null) response.put("providerSettlementNo", result.providerSettlementNo());
        return InternalFundsSigner.signedResponse(payoutSecret,path,signature,response);
    }

    @org.springframework.web.bind.annotation.GetMapping("/capabilities")
    public Map<String,Object> capabilities(@RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                           @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/payout/capabilities";
        requireProof(path,Map.of(),timestamp,signature);
        return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of("channels",payoutService.availableChannels()));
    }

    @PostMapping("/verify-payee")
    public Map<String,Object> verifyPayee(@RequestBody Map<String,Object> body,
                                         @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                         @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/payout/verify-payee";
        requireProof(path,body,timestamp,signature);
        boolean verified="YEEPAY".equals(body.get("channel")) && payoutService.verifyPayee(new PayoutGateway.PayeeRef(null,"YEEPAY",null,
                asText(body.get("yeepayMerchantNo")),asText(body.get("settleCardId")),asText(body.get("cardFingerprint")),asText(body.get("accountName")),null,asText(body.get("yeepayParentMerchantNo"))));
        return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of("verified",verified));
    }

    private void requireProof(String path,Map<String,?> body,String timestamp,String signature) {
        if (!InternalFundsSigner.verify(payoutSecret,path,body,timestamp,signature))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"出款内部请求签名无法核实");
    }

    private Long asLong(Object value) {
        if (value==null) return null;
        try { return new java.math.BigDecimal(value.toString()).longValueExact(); }
        catch (RuntimeException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"出款数值参数无效"); }
    }

    private String asText(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String requiredText(Object value) {
        String text=asText(value);
        if (text==null || text.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"出款原请求号或渠道缺失");
        return text;
    }
}
