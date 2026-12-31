package com.wuling.trade.pay.payout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import com.wuling.common.security.InternalFundsSigner;

import java.util.HashMap;
import java.util.Map;

/**
 * 提现出款结果转发器（trade → server 内部接口）。
 *
 * <p>微信转账回调打给 trade-service 验签解密后，通过本类把「某提现单成功/失败」
 * 转发给 server 的 {@code /internal/withdrawals/{withdrawNo}/payout-result}，
 * 由 server 收敛提现状态。
 *
 * <p>转发失败抛出异常，由原渠道重试回调，渠道查单任务同时补偿。
 */
@Component
public class PayoutResultForwarder {

    private static final Logger log = LoggerFactory.getLogger(PayoutResultForwarder.class);

    private final RestClient serverInternalRestClient;
    @org.springframework.beans.factory.annotation.Value("${app.pay.callback-secret:}")
    private String payoutSecret;

    public PayoutResultForwarder(@Qualifier("serverInternalRestClient") RestClient serverInternalRestClient) {
        this.serverInternalRestClient = serverInternalRestClient;
    }

    /**
     * 转发转账结果给 server。
     *
     * @param withdrawNo 提现单号
     * @param success    是否成功
     * @param failReason 失败原因（success=false 时有效）
     */
    public void forward(String withdrawNo, boolean success, String failReason) {
        forward(withdrawNo, success, failReason, null, null);
    }

    public void forward(String withdrawNo, boolean success, String failReason, String channel, Long amountFen) {
        forward(withdrawNo, success, failReason, channel, amountFen, null);
    }

    public void forward(String withdrawNo, boolean success, String failReason, String channel, Long amountFen,
                        String merchantNo) {
        forward(withdrawNo,success,failReason,channel,amountFen,merchantNo,null,null,null);
    }

    public void forward(String withdrawNo, boolean success, String failReason, String channel, Long amountFen,
                        String merchantNo,Long actualReceivedFen,Long feeFen,String providerSettlementNo) {
        forward(withdrawNo,success,failReason,channel,amountFen,merchantNo,actualReceivedFen,feeFen,providerSettlementNo,null);
    }

    public void forward(String withdrawNo, boolean success,String failReason,String channel,Long amountFen,String merchantNo,
                        Long actualReceivedFen,Long feeFen,String providerSettlementNo,String originalParentMerchantNo) {
        forward(withdrawNo,success,failReason,channel,amountFen,merchantNo,actualReceivedFen,feeFen,providerSettlementNo,originalParentMerchantNo,null,null);
    }

    public void forward(String withdrawNo, boolean success,String failReason,String channel,Long amountFen,String merchantNo,
                        Long actualReceivedFen,Long feeFen,String providerSettlementNo,String originalParentMerchantNo,String wxAppId,String wxOpenidFingerprint) {
        Map<String, Object> body = new HashMap<>();
        body.put("success", success);
        body.put("failReason", failReason == null ? "" : failReason);
        if (channel != null) body.put("channel", channel);
        if (amountFen != null) body.put("amountFen", amountFen);
        if (merchantNo != null) body.put("merchantNo", merchantNo);
        if (actualReceivedFen != null) body.put("actualReceivedFen",actualReceivedFen);
        if (feeFen != null) body.put("feeFen",feeFen);
        if (providerSettlementNo != null) body.put("providerSettlementNo",providerSettlementNo);
        if (originalParentMerchantNo!=null) body.put("yeepayParentMerchantNo",originalParentMerchantNo);
        if (wxAppId!=null) body.put("wxAppId",wxAppId);
        if (wxOpenidFingerprint!=null) body.put("wxOpenidFingerprint",wxOpenidFingerprint);
        try {
            String path="/internal/withdrawals/"+withdrawNo+"/payout-result";
            var proof=InternalFundsSigner.sign(payoutSecret,path,body);
            @SuppressWarnings("unchecked") Map<String,Object> response = serverInternalRestClient.post()
                    .uri("/internal/withdrawals/{no}/payout-result", withdrawNo)
                    .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                    .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature())
                    .body(body)
                    .retrieve()
                    .body(Map.class);
            if (!InternalFundsSigner.verifyResponse(payoutSecret,path,proof.signature(),response) || !Boolean.TRUE.equals(response.get("ok"))) {
                throw new IllegalStateException("提现结果未被服务端确认接收");
            }
        } catch (Exception e) {
            log.error("转发提现出款结果失败 withdrawNo={} success={} err={}",
                    withdrawNo, success, e.getMessage());
            throw e;
        }
    }
}
