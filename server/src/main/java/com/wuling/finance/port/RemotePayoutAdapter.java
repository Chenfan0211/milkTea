package com.wuling.finance.port;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import com.wuling.common.security.InternalFundsSigner;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link PayoutPort} 的远程实现。
 *
 * <p>调用 trade-service 的 {@code /internal/payout/apply} 与 {@code /query}。
 * 微信通道由 trade-service 按 userId 查 openid 发起转账；
 * 易宝通道由本适配器把 server 侧查得的子商户号与结算卡 ID 一并下发。
 *
 * <p>只有下游明确拒绝才返回 accepted=false，结果未知保持处理中，等待渠道查单确认。
 */
@Component
public class RemotePayoutAdapter implements PayoutPort {

    private static final Logger log = LoggerFactory.getLogger(RemotePayoutAdapter.class);

    private final RestClient internalRestClient;
    @org.springframework.beans.factory.annotation.Value("${app.pay.callback-secret:}")
    private String payoutSecret;

    public RemotePayoutAdapter(RestClient internalRestClient) {
        this.internalRestClient = internalRestClient;
    }

    @Override
    @SuppressWarnings("unchecked")
    public PayoutResult transfer(String withdrawNo, long amountFen, Payee payee, String remark) {
        if (payee == null) {
            return new PayoutResult(false, false, null, "收款方信息缺失");
        }
        Map<String, Object> body = new HashMap<>();
        body.put("withdrawNo", withdrawNo);
        body.put("amountFen", amountFen);
        body.put("remark", remark == null ? "五零时光提现" : remark);
        body.put("userId", payee.userId());
        body.put("subjectId", payee.subjectId());
        body.put("channel", payee.channel());
        if (payee.yeepayMerchantNo() != null) {
            body.put("yeepayMerchantNo", payee.yeepayMerchantNo());
        }
        if (payee.settleCardId() != null) {
            body.put("settleCardId", payee.settleCardId());
        }

        if (payee.cardFingerprint() != null) body.put("cardFingerprint", payee.cardFingerprint());
        if (payee.accountName() != null) body.put("accountName", payee.accountName());
        if (payee.wxOpenidFingerprint()!=null) body.put("wxOpenidFingerprint",payee.wxOpenidFingerprint());
        if (payee.wxAppId()!=null) body.put("wxAppId",payee.wxAppId());
        if (payee.yeepayParentMerchantNo()!=null) body.put("yeepayParentMerchantNo",payee.yeepayParentMerchantNo());
        try {
            Map<String, Object> response = signedPost("/internal/payout/apply",body);
            if (response == null) {
                return new PayoutResult(true, false, null, "出款服务无响应，结果待确认");
            }
            if (!(response.get("accepted") instanceof Boolean)) {
                return new PayoutResult(true, false, null, "出款服务响应无受理状态，结果待确认");
            }
            if (payee.channel() == null || !payee.channel().equalsIgnoreCase(String.valueOf(response.get("channel")))) {
                return new PayoutResult(true, false, null, "出款服务响应缺少原渠道确认，结果待查询");
            }
            if (!withdrawNo.equals(response.get("withdrawNo")) || !Long.valueOf(amountFen).equals(number(response.get("amountFen")))) {
                return new PayoutResult(true,false,null,"出款受理回执请求号或金额不符，继续核对");
            }
            boolean accepted = Boolean.TRUE.equals(response.get("accepted"));
            boolean immediatePaid = "MOCK".equalsIgnoreCase(payee.channel()) && Boolean.TRUE.equals(response.get("immediatePaid"));
            String batchNo = response.get("batchNo") == null ? null : String.valueOf(response.get("batchNo"));
            String failReason = response.get("failReason") == null ? null : String.valueOf(response.get("failReason"));
            return new PayoutResult(accepted, immediatePaid, batchNo, failReason);
        } catch (Exception e) {
            log.error("提现出款调用失败 withdrawNo={} channel={} err={}",
                    withdrawNo, payee.channel(), e.getMessage());
            return new PayoutResult(true, false, null, "出款服务调用结果待确认：" + e.getMessage());
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public PayoutQueryResult query(String withdrawNo, String yeepayMerchantNo) {
        return query(withdrawNo, yeepayMerchantNo, null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public PayoutQueryResult query(String withdrawNo, String yeepayMerchantNo, String channel) {
        return query(withdrawNo,yeepayMerchantNo,channel,null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public PayoutQueryResult query(String withdrawNo,String yeepayMerchantNo,String channel,String originalParentMerchantNo) {
        return query(withdrawNo,yeepayMerchantNo,channel,originalParentMerchantNo,null,null);
    }

    @Override
    public PayoutQueryResult query(String withdrawNo,String yeepayMerchantNo,String channel,String originalParentMerchantNo,String wxAppId,String wxOpenidFingerprint) {
        Map<String, Object> body = new HashMap<>();
        body.put("withdrawNo", withdrawNo);
        if (channel != null && !channel.isBlank()) body.put("channel", channel);
        if (yeepayMerchantNo != null && !yeepayMerchantNo.isBlank()) {
            body.put("yeepayMerchantNo", yeepayMerchantNo);
        }
        if (originalParentMerchantNo!=null && !originalParentMerchantNo.isBlank()) body.put("yeepayParentMerchantNo",originalParentMerchantNo);
        if (wxAppId!=null) body.put("wxAppId",wxAppId);
        if (wxOpenidFingerprint!=null) body.put("wxOpenidFingerprint",wxOpenidFingerprint);
        try {
            Map<String, Object> response = signedPost("/internal/payout/query",body);
            if (response == null) {
                return null;
            }
            boolean supported = Boolean.TRUE.equals(response.get("supported"));
            if (!supported) {
                return new PayoutQueryResult(false, null, null);
            }
            if (channel == null || !channel.equalsIgnoreCase(String.valueOf(response.get("channel")))
                    || !withdrawNo.equals(response.get("withdrawNo"))
                    || !java.util.Objects.equals(yeepayMerchantNo,response.get("merchantNo"))
                    || !java.util.Objects.equals(originalParentMerchantNo,response.get("parentMerchantNo"))
                    || !java.util.Objects.equals(wxAppId,response.get("wxAppId"))
                    || !java.util.Objects.equals(wxOpenidFingerprint,response.get("wxOpenidFingerprint"))) return null;
            String status = response.get("status") == null ? null : String.valueOf(response.get("status"));
            String failReason = response.get("failReason") == null ? null : String.valueOf(response.get("failReason"));
            Long amountFen = response.get("amountFen") == null ? null
                    : new java.math.BigDecimal(response.get("amountFen").toString()).longValueExact();
            return new PayoutQueryResult(true, status, failReason, amountFen,
                    number(response.get("actualReceivedFen")), number(response.get("feeFen")),
                    response.get("providerSettlementNo") == null ? null : response.get("providerSettlementNo").toString());
        } catch (Exception e) {
            // 查不到是补偿流程的正常分支，不视为故障
            log.warn("提现出款查询失败 withdrawNo={} err={}", withdrawNo, e.getMessage());
            return null;
        }
    }
    private Long number(Object value) {
        return value == null ? null : new java.math.BigDecimal(value.toString()).longValueExact();
    }

    @Override
    public boolean verifyPayee(Payee payee) {
        try {
            if (payee == null || payee.cardFingerprint() == null || payee.accountName() == null) return false;
            Map<String,Object> body=new HashMap<>(Map.of("channel",payee.channel(),"yeepayMerchantNo",payee.yeepayMerchantNo(),"settleCardId",payee.settleCardId(),
                    "cardFingerprint",payee.cardFingerprint(),"accountName",payee.accountName()));
            if (payee.yeepayParentMerchantNo()!=null) body.put("yeepayParentMerchantNo",payee.yeepayParentMerchantNo());
            Map<?,?> response = signedPost("/internal/payout/verify-payee",body);
            return response != null && Boolean.TRUE.equals(response.get("verified"));
        } catch (RuntimeException e) { return false; }
    }

    @Override
    public java.util.Set<String> availableChannels() {
        try {
            String path="/internal/payout/capabilities";
            var proof=InternalFundsSigner.sign(payoutSecret,path,Map.of());
            Map<String,Object> response = internalRestClient.get().uri(path)
                    .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                    .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature())
                    .retrieve().body(Map.class);
            if (!InternalFundsSigner.verifyResponse(payoutSecret,path,proof.signature(),response)) return java.util.Set.of();
            if (response != null && response.get("channels") instanceof java.util.Collection<?> channels) {
                return channels.stream().map(Object::toString).collect(java.util.stream.Collectors.toUnmodifiableSet());
            }
        } catch (RuntimeException e) {
            log.warn("出款渠道能力查询失败");
        }
        return java.util.Set.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> signedPost(String path,Map<String,Object> body) {
        var proof=InternalFundsSigner.sign(payoutSecret,path,body);
        Map<String,Object> response=internalRestClient.post().uri(path)
                .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature())
                .body(body).retrieve().body(Map.class);
        if (!InternalFundsSigner.verifyResponse(payoutSecret,path,proof.signature(),response))
            throw new IllegalStateException("出款服务回执签名无法核实");
        return response;
    }
}
