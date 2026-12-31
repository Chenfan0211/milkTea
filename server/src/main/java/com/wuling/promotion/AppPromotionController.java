package com.wuling.promotion;

import com.wuling.common.api.PageResult;
import com.wuling.common.api.Result;
import com.wuling.security.CurrentUser;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/app/promotion")
public class AppPromotionController {
    private final PromotionIdentityService identities;
    private final PromotionPurchaseService purchases;
    private final PromotionQrService qr;

    public AppPromotionController(PromotionIdentityService identities,PromotionPurchaseService purchases,
                                  PromotionQrService qr) {
        this.identities=identities;
        this.purchases=purchases;
        this.qr=qr;
    }

    @GetMapping("/profile")
    public Result<Map<String,Object>> profile(){
        return Result.ok(identities.profile(CurrentUser.require()));
    }

    @GetMapping("/fans")
    public Result<PageResult<Map<String,Object>>> fans(@RequestParam(defaultValue="1") long current,
                                                        @RequestParam(defaultValue="10") long size){
        return Result.ok(identities.fans(CurrentUser.require(),current,size));
    }

    public record BindRequest(String inviteCode){}

    @PostMapping("/bind")
    public Result<Map<String,Object>> bind(@RequestBody BindRequest request){
        return Result.ok(identities.bind(CurrentUser.require(),request.inviteCode()));
    }

    @GetMapping("/qrcode")
    public Result<Map<String,Object>> qrcode(){
        return Result.ok(qr.qrcode(CurrentUser.require()));
    }

    @GetMapping("/tiers")
    public Result<?> tiers(){
        return Result.ok(identities.profile(CurrentUser.require()).get("tiers"));
    }

    public record UpgradeRequest(String level,String payChannel,String clientRequestId){}

    @PostMapping("/upgrade")
    public Result<Map<String,Object>> upgrade(@RequestBody UpgradeRequest request){
        return Result.ok(purchases.upgrade(CurrentUser.require(),request.level(),request.payChannel(),request.clientRequestId()));
    }

    @GetMapping("/orders/{orderNo}")
    public Result<Map<String,Object>> order(@PathVariable String orderNo) {
        return Result.ok(purchases.order(orderNo,CurrentUser.require()));
    }

    @GetMapping("/orders")
    public Result<PageResult<Map<String,Object>>> orders(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="20") long size) {
        return Result.ok(purchases.orders(CurrentUser.require(),current,size));
    }
}
