package com.wuling.promotion;

import com.wuling.auth.service.AdminRbacGuard;
import com.wuling.common.api.PageResult;
import com.wuling.common.api.Result;
import com.wuling.security.AdminUser;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/promotion")
public class AdminPromotionController {
    private final PromotionIdentityService identities;
    private final PromotionPurchaseService purchases;
    private final AdminRbacGuard guard;

    public AdminPromotionController(PromotionIdentityService identities,PromotionPurchaseService purchases,AdminRbacGuard guard) {
        this.identities=identities;
        this.purchases=purchases;
        this.guard=guard;
    }

    private void access() {
        guard.assertMenuAccess("subject_leader","推广管理");
    }

    @GetMapping("/users")
    public Result<PageResult<Map<String,Object>>> users(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="10") long size,@RequestParam(required=false) String search) {
        access(); return Result.ok(identities.users(current,size,search));
    }

    @GetMapping("/fans")
    public Result<PageResult<Map<String,Object>>> fans(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="10") long size,@RequestParam(required=false) String search) {
        access(); return Result.ok(identities.adminFans(current,size,search));
    }

    @GetMapping("/fans/{fanUserId}/logs")
    public Result<PageResult<Map<String,Object>>> fanLogs(@PathVariable long fanUserId,
            @RequestParam(defaultValue="1") long current,@RequestParam(defaultValue="20") long size) {
        access(); return Result.ok(identities.fanLogs(fanUserId,current,size));
    }

    @GetMapping("/users/{userId}/logs")
    public Result<PageResult<Map<String,Object>>> levelLogs(@PathVariable long userId,
            @RequestParam(defaultValue="1") long current,@RequestParam(defaultValue="20") long size) {
        access(); return Result.ok(identities.levelLogs(userId,current,size));
    }

    @GetMapping("/rules")
    public Result<PageResult<Map<String,Object>>> rules(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="20") long size,@RequestParam(required=false) String search) {
        access(); return Result.ok(identities.adminRules(current,size,search));
    }

    @GetMapping("/stores")
    public Result<PageResult<Map<String,Object>>> stores(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="10") long size,@RequestParam(required=false) String search) {
        access(); return Result.ok(identities.stores(current,size,search));
    }

    @GetMapping("/partners")
    public Result<PageResult<Map<String,Object>>> partners(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="10") long size,@RequestParam(required=false) String search) {
        access(); return Result.ok(identities.partners(current,size,search));
    }

    @GetMapping("/orders")
    public Result<PageResult<Map<String,Object>>> orders(@RequestParam(defaultValue="1") long current,
            @RequestParam(defaultValue="20") long size,@RequestParam(required=false) String search) {
        access(); return Result.ok(purchases.adminOrders(current,size,search));
    }

    public record LevelRequest(String level,String reason){}

    @PutMapping("/users/{userId}/level")
    public Result<?> level(@PathVariable long userId,@RequestBody LevelRequest request){
        access(); purchases.adminLevel(userId,request.level(),request.reason(),operator()); return Result.ok(null);
    }

    public record RebindRequest(long parentUserId,String reason){}

    @PutMapping("/fans/{fanUserId}/rebind")
    public Result<?> rebind(@PathVariable long fanUserId,@RequestBody RebindRequest request) {
        access(); identities.rebind(fanUserId,request.parentUserId(),request.reason(),operator()); return Result.ok(null);
    }

    @PutMapping("/rules/{identity}")
    public Result<Map<String,Object>> rule(@PathVariable String identity,@RequestBody Map<String,Object> values) {
        access(); return Result.ok(identities.updateRule(identity,values,operator()));
    }

    @GetMapping("/rules/{identity}/logs")
    public Result<PageResult<Map<String,Object>>> ruleLogs(@PathVariable String identity,
            @RequestParam(defaultValue="1") long current,@RequestParam(defaultValue="20") long size) {
        access(); return Result.ok(identities.ruleLogs(identity,current,size));
    }

    public record StoreTierRequest(String identity){}

    @PutMapping("/stores/{subjectId}/tier")
    public Result<?> storeTier(@PathVariable long subjectId,@RequestBody StoreTierRequest request) {
        access(); identities.setStoreTier(subjectId,request.identity(),operator()); return Result.ok(null);
    }

    public record PartnerTierRequest(List<String> identities){}

    @PutMapping("/partners/{userId}/tiers")
    public Result<?> partnerTiers(@PathVariable long userId,@RequestBody PartnerTierRequest request) {
        access(); identities.setPartnerTiers(userId,request.identities(),operator()); return Result.ok(null);
    }

    private String operator(){
        return "admin:"+AdminUser.require();
    }
}
