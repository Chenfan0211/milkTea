package com.wuling.finance.controller;

import com.wuling.common.api.Result;
import com.wuling.common.api.PageResult;
import com.wuling.finance.entity.ReconcileIssue;
import com.wuling.finance.service.ReconcileService;
import com.wuling.finance.service.FundRecoveryService;
import com.wuling.finance.service.FundingSubsidyService;
import com.wuling.auth.service.AdminRbacGuard;
import com.wuling.security.AdminUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 资金对账管理接口（第 8 期）。
 *
 * <p>供后台查看与处理对账异常。路径在 {@code /api/v1/admin/finance/**} 下，
 * 由网关统一鉴权。
 */
@RestController
@RequestMapping("/api/v1/admin/finance/reconcile")
public class ReconcileController {

    private final ReconcileService reconcileService;
    @org.springframework.beans.factory.annotation.Autowired
    private AdminRbacGuard guard;
    @org.springframework.beans.factory.annotation.Autowired
    private FundRecoveryService recoveries;
    @org.springframework.beans.factory.annotation.Autowired
    private FundingSubsidyService subsidies;

    public ReconcileController(ReconcileService reconcileService) {
        this.reconcileService = reconcileService;
    }

    /** 待处理的对账异常 */
    @GetMapping("/issues")
    public Result<List<ReconcileIssue>> issues() {
        guard.assertMenuAccess("finance_reconcile","对账异常");
        return Result.ok(reconcileService.openIssues());
    }

    /** 手动触发一次对账（排查/验证用） */
    @PostMapping("/run")
    public Result<Map<String, Object>> run() {
        guard.assertMenuAccess("finance_reconcile","执行对账");
        int found = reconcileService.reconcile();
        return Result.ok(Map.of("newIssues", found));
    }

    /**
     * 处理异常。
     *
     * @param status RESOLVED（已处理）或 IGNORED（已忽略）
     */
    @PostMapping("/issues/{id}/resolve")
    public Result<ReconcileIssue> resolve(@PathVariable Long id, @RequestParam String status,
                                          @RequestParam(required=false) String proofNo,@RequestParam String reason) {
        guard.assertMenuAccess("finance_reconcile","核证处理异常");
        return Result.ok(reconcileService.resolve(id, status,proofNo,reason,AdminUser.require()));
    }

    @PostMapping("/issues/{id}/recheck")
    public Result<Void> recheck(@PathVariable Long id,@RequestParam String reason) {
        guard.assertMenuAccess("finance_reconcile","原渠道请求核查");
        reconcileService.requestRecheck(id,reason,AdminUser.require());
        return Result.ok();
    }

    @GetMapping("/recoveries")
    public Result<PageResult<Map<String,Object>>> recoveries(@RequestParam(defaultValue="1") long current,@RequestParam(defaultValue="20") long size) {
        guard.assertMenuAccess("finance_reconcile","待追偿资金");
        return Result.ok(recoveries.listOpen(current,size));
    }

    @PostMapping("/recoveries/{recoveryNo}/recover")
    public Result<Map<String,Object>> recover(@PathVariable String recoveryNo,@RequestParam long amount,@RequestParam String proofNo) {
        guard.assertMenuAccess("finance_reconcile","资金追偿核证");
        return Result.ok(recoveries.recoverOutstanding(recoveryNo,amount,proofNo,AdminUser.require()));
    }

    @GetMapping("/subsidies")
    public Result<PageResult<Map<String,Object>>> subsidies(@RequestParam(defaultValue="1") long current,@RequestParam(defaultValue="20") long size) {
        guard.assertMenuAccess("finance_reconcile","平台补贴");
        return Result.ok(subsidies.list(current,size));
    }

    @PostMapping("/subsidies")
    public Result<Map<String,Object>> propose(@RequestParam String subsidyNo,@RequestParam String orderNo,@RequestParam long subjectId,
                                             @RequestParam String channel,@RequestParam String merchantNo,@RequestParam long amount) {
        guard.assertMenuAccess("finance_reconcile","登记补贴资金");
        return Result.ok(subsidies.propose(subsidyNo,orderNo,subjectId,channel,merchantNo,amount,AdminUser.require()));
    }

    @PostMapping("/subsidies/{subsidyNo}/confirm")
    public Result<Map<String,Object>> confirm(@PathVariable String subsidyNo,@RequestParam long received,@RequestParam String proofNo) {
        guard.assertMenuAccess("finance_reconcile","复核补贴资金");
        return Result.ok(subsidies.confirm(subsidyNo,received,proofNo,AdminUser.require()));
    }

    @PostMapping("/subsidies/{subsidyNo}/cancel")
    public Result<Map<String,Object>> cancel(@PathVariable String subsidyNo,@RequestParam String reason) {
        guard.assertMenuAccess("finance_reconcile","撤销待复核补贴");
        return Result.ok(subsidies.cancel(subsidyNo,reason,AdminUser.require()));
    }
}
