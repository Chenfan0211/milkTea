package com.wuling.trade.pay.promotion;

import com.wuling.common.api.Result;
import com.wuling.security.CurrentUser;
import com.wuling.trade.pay.ClientIpResolver;
import com.wuling.trade.pay.wxpay.WxPayPrepayResult;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/app/payments/promotion")
public class PromotionPaymentController {
    private final PromotionPaymentService payments;
    public PromotionPaymentController(PromotionPaymentService payments) { this.payments=payments; }
    public record Prepay(String orderNo) { }
    public record Refund(String orderNo,String reason) { }

    @PostMapping("/prepay")
    public Result<WxPayPrepayResult> prepay(@RequestBody Prepay request) {
        return Result.ok(payments.prepay(request.orderNo(),CurrentUser.require(),ClientIpResolver.resolve()));
    }
    @PostMapping("/refund")
    public Result<Map<String,Object>> refund(@RequestBody Refund request) {
        return Result.ok(payments.refund(request.orderNo(),CurrentUser.require(),request.reason()));
    }
    @PostMapping("/cancel")
    public Result<Map<String,Object>> cancel(@RequestBody Prepay request) {
        return Result.ok(payments.cancel(request.orderNo(),CurrentUser.require()));
    }
}
