package com.wuling.finance.controller;

import com.wuling.finance.service.WithdrawalService;
import com.wuling.finance.entity.Withdrawal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.bind.annotation.PathVariable;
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
 * 提现出款结果内部回调（供 trade-service 转发微信转账结果）。
 *
 * <p><b>为什么是内部接口</b>：微信转账回调打给 trade-service（承载 SDK 与验签），
 * trade 验签解密后，把「某提现单成功/失败」通过本接口回传 server，
 * server 据此收敛提现状态（confirmPaid / confirmFailed）。
 *
 * <p><b>安全约束</b>：{@code /internal/**} 不在网关路由范围，且仅监听 127.0.0.1，
 * 不经公网暴露。本接口只接受 trade 服务端转发，不接受前端。
 */
@RestController
@RequestMapping("/internal/withdrawals")
public class WithdrawalPayoutCallbackController {

    private final WithdrawalService withdrawalService;
    private final ObjectMapper json = new ObjectMapper();
    @org.springframework.beans.factory.annotation.Value("${app.pay.callback-secret:}")
    private String payoutSecret;

    public WithdrawalPayoutCallbackController(WithdrawalService withdrawalService) {
        this.withdrawalService = withdrawalService;
    }

    /**
     * 接收转账结果。
     *
     * @param withdrawNo 提现单号
     * @param body       { success: boolean, failReason: string }
     */
    @PostMapping("/{withdrawNo}/payout-result")
    public Map<String, Object> payoutResult(@PathVariable String withdrawNo,
                                            @RequestBody Map<String, Object> body,
                                            @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                            @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/withdrawals/"+withdrawNo+"/payout-result";
        if (!InternalFundsSigner.verify(payoutSecret,path,body,timestamp,signature))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"提现结果转发签名无法核实");
        boolean success = Boolean.TRUE.equals(body.get("success"));
        String failReason = body.get("failReason") == null ? null : String.valueOf(body.get("failReason"));
        String channel = body.get("channel") == null ? null : String.valueOf(body.get("channel"));
        if (!("YEEPAY".equalsIgnoreCase(channel)||"WXPAY".equalsIgnoreCase(channel))
                || !sameSettlementMerchant(withdrawNo, channel,body)) {
            // 历史单缺少提交商编时交给服务端主动查单，不收敛未经原商编校验的回调。
            return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of("ok",false));
        }
        Long amountFen=number(body.get("amountFen"));
        Long actual=number(body.get("actualReceivedFen"));
        Long fee=number(body.get("feeFen"));
        String providerNo=body.get("providerSettlementNo") == null ? null : body.get("providerSettlementNo").toString();
        boolean confirmed;
        if (success) {
            confirmed=withdrawalService.confirmPaid(withdrawNo, channel, amountFen, actual, fee, providerNo);
        } else {
            if (!Boolean.FALSE.equals(body.get("success"))) {
                return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of("ok",false));
            }
            confirmed=withdrawalService.confirmFailed(withdrawNo,
                    failReason == null || failReason.isBlank() ? "渠道确认出款失败" : failReason, channel,amountFen,actual,fee,providerNo);
        }
        return InternalFundsSigner.signedResponse(payoutSecret,path,signature,Map.of("ok",confirmed));
    }

    private boolean sameSettlementMerchant(String withdrawNo, String channel,Map<String,Object> body) {
        Withdrawal withdrawal = withdrawalService.findByNo(withdrawNo);
        Object merchantNo=body.get("merchantNo");
        Object parentNo=body.get("yeepayParentMerchantNo");
        if (merchantNo == null || withdrawal == null || withdrawal.getPayeeSnapshot() == null) return false;
        try {
            var snapshot=json.readTree(withdrawal.getPayeeSnapshot());
            String expected = snapshot.path("WXPAY".equalsIgnoreCase(channel) ? "wxMerchantNo" : "yeepayMerchantNo").asText();
            String parent=snapshot.path("yeepayParentMerchantNo").asText("");
            if ("YEEPAY".equalsIgnoreCase(channel) && !parent.isBlank() && (parentNo==null || !parent.equals(parentNo.toString()))) return false;
            if ("WXPAY".equalsIgnoreCase(channel)) {
                String app=snapshot.path("wxAppId").asText("");
                String fingerprint=snapshot.path("wxOpenidFingerprint").asText("");
                if (app.isBlank() || fingerprint.isBlank() || !app.equals(body.get("wxAppId")) || !fingerprint.equals(body.get("wxOpenidFingerprint"))) return false;
            }
            return !expected.isBlank() && expected.equals(merchantNo.toString());
        } catch (Exception e) {
            return false;
        }
    }
    private Long number(Object value) { return value == null ? null : new java.math.BigDecimal(value.toString()).longValueExact(); }
}
