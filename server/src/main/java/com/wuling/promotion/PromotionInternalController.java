package com.wuling.promotion;

import com.wuling.common.mq.event.MallPromotionSnapshot;
import org.springframework.web.bind.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.security.InternalFundsSigner;

import java.util.Map;

/** Internal-only domain endpoints, excluded from public gateway routing. */
@RestController
@RequestMapping("/internal")
public class PromotionInternalController {
    private final PromotionIdentityService identities;
    private final PromotionPurchaseService purchases;
    private com.wuling.finance.service.PromotionPurchaseFinanceService finance;
    @org.springframework.beans.factory.annotation.Autowired
    private com.fasterxml.jackson.databind.ObjectMapper json;
    private String callbackSecret;
    @Value("${app.pay.callback-secret:}")
    void setCallbackSecret(String secret) { callbackSecret=secret; }

    @org.springframework.beans.factory.annotation.Autowired
    void setFinance(com.wuling.finance.service.PromotionPurchaseFinanceService finance) { this.finance=finance; }

    public PromotionInternalController(PromotionIdentityService identities,PromotionPurchaseService purchases) {
        this.identities=identities;
        this.purchases=purchases;
    }

    @GetMapping("/mall-promotion")
    public MallPromotionSnapshot resolve(@RequestParam(required=false) Long userId){
        return identities.resolve(userId);
    }

    @GetMapping("/mall-promotion/tier")
    public Map<String,Object> tier(@RequestParam long userId){
        return identities.dividendTier(userId);
    }

    @GetMapping("/promotion/account")
    public Map<String,Object> account(@RequestParam long userId,@RequestParam(defaultValue="false") boolean create){
        return identities.account(userId,create);
    }

    @GetMapping("/promotion/orders/{orderNo}")
    public Map<String,Object> order(@PathVariable String orderNo,
                                    @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                    @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        return signed(orderNo,"",Map.of(),timestamp,signature,()->purchases.order(orderNo,null));
    }

    public record PaidRequest(String transactionId,long amount,String channel){}

    @PostMapping("/promotion/orders/{orderNo}/paid")
    public Map<String,Object> paid(@PathVariable String orderNo,@RequestBody Map<String,Object> request,
                                   @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                   @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature){
        return signed(orderNo,"/paid",request,timestamp,signature,()->{
            Map<String,Object> result=purchases.markPaid(orderNo,text(request,"transactionId"),amount(request),text(request,"channel"));
            if(finance!=null) finance.sync(orderNo);return result;
        });
    }

    /** Trade invokes this only after proving that payment was never submitted or confirming gateway closure. */
    @PostMapping("/promotion/orders/{orderNo}/cancel")
    public Map<String,Object> cancel(@PathVariable String orderNo,@RequestBody Map<String,Object> request,
                                     @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                     @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        return signed(orderNo,"/cancel",request,timestamp,signature,()->purchases.cancel(orderNo));
    }

    public record RefundedRequest(String refundNo,long amount){}

    @PostMapping("/promotion/orders/{orderNo}/refunding")
    public Map<String,Object> refunding(@PathVariable String orderNo,@RequestBody Map<String,Object> request,
                                        @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                        @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature){
        return signed(orderNo,"/refunding",request,timestamp,signature,()->purchases.markRefunding(orderNo,text(request,"refundNo"),amount(request)));
    }

    public record RefundFailedRequest(String refundNo){}

    @PostMapping("/promotion/orders/{orderNo}/refund-failed")
    public Map<String,Object> refundFailed(@PathVariable String orderNo,@RequestBody Map<String,Object> request,
                                           @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                           @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature){
        return signed(orderNo,"/refund-failed",request,timestamp,signature,()->purchases.markRefundFailed(orderNo,text(request,"refundNo")));
    }

    @PostMapping("/promotion/orders/{orderNo}/refunded")
    public Map<String,Object> refunded(@PathVariable String orderNo,@RequestBody Map<String,Object> request,
                                       @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                       @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature){
        return signed(orderNo,"/refunded",request,timestamp,signature,()->{
            Map<String,Object> result=purchases.markRefunded(orderNo,text(request,"refundNo"),amount(request));
            if(finance!=null) finance.sync(orderNo);return result;
        });
    }

    private Map<String,Object> signed(String orderNo,String action,Map<String,Object> body,String timestamp,String signature,
                                      java.util.function.Supplier<Map<String,Object>> handler) {
        String path="/internal/promotion/orders/"+orderNo+action;
        if (!InternalFundsSigner.verify(callbackSecret,path,body,timestamp,signature)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"等级资金请求未通过认证");
        Map<String,Object> result;
        try {result=handler.get();}
        catch(BusinessException e){result=Map.of("code",e.getCode(),"message",e.getMessage()==null?"等级订单处理失败":e.getMessage());}
        // JDBC 时间字段等先用应用实际 JSON 序列化口径转成普通 JSON 值；签名与线上 HTTP 正文保持一致。
        @SuppressWarnings("unchecked") Map<String,Object> wire=json.convertValue(result,Map.class);
        return InternalFundsSigner.signedResponse(callbackSecret,path,signature,wire);
    }

    private String text(Map<String,Object> body,String key) {
        if (!(body.get(key) instanceof String value) || value.isBlank()) throw new BusinessException("等级资金参数缺失");
        return value;
    }

    private long amount(Map<String,Object> body) {
        try {return new java.math.BigDecimal(body.get("amount").toString()).longValueExact();}
        catch(RuntimeException e){throw new BusinessException("等级资金金额无效");}
    }
}
