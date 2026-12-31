package com.wuling.finance.divide;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.wuling.common.security.InternalFundsSigner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退款归集明细内部接口（供 trade-service 在发起易宝退款时调用）。
 *
 * <p><b>为什么由 server 提供</b>：归集明细依赖 {@code settlement_record}
 * 的分账进度与 {@code yeepay_divide_detail_no}，这些数据属 finance 域。
 * trade-service 发起退款时通过本接口索取，避免反向依赖 finance 的表结构。
 *
 * <p><b>安全</b>：{@code /internal/**} 不经网关路由，各服务仅监听 127.0.0.1。
 */
@RestController
@RequestMapping("/internal/yeepay")
public class DivideRefundInternalController {

    private static final Logger log = LoggerFactory.getLogger(DivideRefundInternalController.class);

    private final DivideRefundService divideRefundService;
    private String callbackSecret;

    @Value("${app.pay.callback-secret:}")
    void setCallbackSecret(String secret) { callbackSecret=secret; }

    public DivideRefundInternalController(DivideRefundService divideRefundService) {
        this.divideRefundService = divideRefundService;
    }

    /**
     * 构造退款的 {@code divideBackDetail}。
     *
     * @param body { orderId, refundAmountFen, refundRatio, subjectRefundAmounts?, platformRefundAmount?, refundNo? }
     * @return { detail: [...] }；整单未分账时 detail 为空数组
     */
    @PostMapping("/refund/divide-back-detail")
    public Map<String, Object> buildDetail(@RequestBody Map<String, Object> body,
                                           @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                           @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/yeepay/refund/divide-back-detail";authorize(path,body,timestamp,signature);
        List<Map<String, Object>> detail;
        try {
            Long orderId=toLong(body.get("orderId")),refundAmountFen=toLong(body.get("refundAmountFen")),ratioRaw=toLong(body.get("refundRatio"));
            if (orderId==null || refundAmountFen==null || orderId<=0L || refundAmountFen<=0L || ratioRaw!=null && (ratioRaw<0L || ratioRaw>10000L)) throw new IllegalArgumentException("退款金额或比例不合法");
            Integer refundRatio=ratioRaw==null?null:ratioRaw.intValue();
            Map<Long, Long> exact = toSubjectAmounts(body.get("subjectRefundAmounts"));
            Long platformAmount = toLong(body.get("platformRefundAmount"));
            String merchantNo=str(body.get("merchantNo"));
            if (merchantNo==null || merchantNo.isBlank()) throw new IllegalStateException("退款原付款商编未核证");
            detail = divideRefundService.buildDivideBackDetail(orderId, refundAmountFen, refundRatio,
                    exact, platformAmount, str(body.get("refundNo")),merchantNo);
        } catch (Exception e) {
            log.warn("退款归集资金待核证 orderId={} err={}",body.get("orderId"),e.getMessage());
            return InternalFundsSigner.signedResponse(callbackSecret,path,signature,Map.of("verified",false,"detail",List.of(),"message","原资金归集明细尚未核证"));
        }
        return InternalFundsSigner.signedResponse(callbackSecret,path,signature,Map.of("verified",true,"detail",detail==null?List.of():detail));
    }

    /**
     * 上报归集失败（供 trade-service 在易宝返回归集失败时调用）。
     *
     * <p>归集失败意味着平台已垫付，必须入对账池否则无人追偿。
     */
    @PostMapping("/refund/collect-failure")
    @SuppressWarnings("unchecked")
    public Map<String, Object> collectFailure(@RequestBody Map<String, Object> body,
                                             @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                             @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/yeepay/refund/collect-failure";authorize(path,body,timestamp,signature);
        String orderNo = str(body.get("orderNo"));
        String refundNo = str(body.get("refundNo"));
        long amountFen = toLong(body.get("amountFen")) == null ? 0L : toLong(body.get("amountFen"));
        String failReason = str(body.get("failReason"));
        List<String> receivers = body.get("receivers") instanceof List<?> list
                ? list.stream().map(String::valueOf).toList()
                : List.of();
        divideRefundService.recordCollectFailure(orderNo, refundNo, amountFen,
                new java.util.HashSet<>(receivers), failReason);
        return InternalFundsSigner.signedResponse(callbackSecret,path,signature,Map.of("ok",true));
    }

    private Map<Long, Long> toSubjectAmounts(Object value) {
        if (value == null) return null;
        if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException("subjectRefundAmounts 必须为键值对象");
        Map<Long, Long> amounts = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            Long subject = toLong(entry.getKey());
            Long amount = toLong(entry.getValue());
            if (subject == null || subject <= 0L || amount == null) throw new IllegalArgumentException("精确退款主体或金额无效");
            if (amounts.putIfAbsent(subject,amount)!=null) throw new IllegalArgumentException("精确退款主体重复");
        }
        return amounts;
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        return new java.math.BigDecimal(v.toString()).longValueExact();
    }

    private void authorize(String path,Map<String,Object> body,String timestamp,String signature) {
        if (!InternalFundsSigner.verify(callbackSecret,path,body,timestamp,signature)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"退款归集内部资金请求未核证");
    }

    private String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
