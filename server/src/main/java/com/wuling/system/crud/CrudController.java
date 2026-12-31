package com.wuling.system.crud;

import com.wuling.common.api.PageResult;
import com.wuling.common.api.Result;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Set;

/**
 * 后台通用 CRUD 接口。
 *
 * 路由：/api/v1/admin/crud/{resource}
 * 资源白名单见 CrudRegistry，未登记的资源返回 404。
 * 鉴权：/api/v1/admin/** 需 JWT（由 SecurityConfig 统一控制）。
 *
 * 注意：固定路径（如 _resources）必须与 /{resource}/{id} 明确区分，
 * 这里把固定路径放在 /meta 前缀下，避免路径变量把 "_resources" 当成 id。
 */
@RestController
@RequestMapping("/api/v1/admin/crud")
public class CrudController {

    private final CrudService crudService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.wuling.auth.service.AdminRbacGuard guard;

    private void checkFinanceAccess(String resource) {
        if ("withdrawals".equals(resource)) guard.assertMenuAccess("finance_withdraw","提现管理");
        if ("reconciles".equals(resource)) guard.assertMenuAccess("finance_reconcile","资金对账");
    }

    public CrudController(CrudService crudService) {
        this.crudService = crudService;
    }

    /** 支持的资源清单（便于前端自检） */
    @GetMapping("/meta/resources")
    public Result<Set<String>> resources() {
        return Result.ok(CrudRegistry.allResources());
    }

    @GetMapping("/{resource}")
    public Result<PageResult<Map<String, Object>>> page(@PathVariable String resource,
                                                        @RequestParam(defaultValue = "1") long current,
                                                        @RequestParam(defaultValue = "10") long size,
                                                        @RequestParam Map<String, String> params) {
        checkFinanceAccess(resource);
        params.remove("current");
        params.remove("size");

        // 约定：以 eq_ 前缀的参数视为「等值过滤」，ge_/lt_ 为「范围过滤」，其余为「模糊搜索」。
        // 例：?eq_subjectType=STORE      -> where subject_type = 'STORE'
        //     ?ge_createTime=2026-01-01  -> where create_time >= '2026-01-01'
        //     ?lt_createTime=2026-02-01  -> where create_time <  '2026-02-01'
        //     ?name=张三                 -> where name like '%张三%'
        // 等值/范围列仍受 CrudRegistry 的 filterable 白名单约束。
        Map<String, String> search = new java.util.LinkedHashMap<>();
        Map<String, String> filters = new java.util.LinkedHashMap<>();
        Map<String, String> ranges = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("eq_")) {
                filters.put(key.substring(3), entry.getValue());
            } else if (key.startsWith("ge_") || key.startsWith("lt_")) {
                ranges.put(key, entry.getValue());
            } else {
                search.put(key, entry.getValue());
            }
        }
        return Result.ok(crudService.page(resource, current, size, search, filters, ranges));
    }

    @GetMapping("/{resource}/{id}")
    public Result<Map<String, Object>> detail(@PathVariable String resource, @PathVariable long id) {
        checkFinanceAccess(resource);
        return Result.ok(crudService.getOne(resource, id));
    }

    @PostMapping("/{resource}")
    public Result<Map<String, Object>> create(@PathVariable String resource,
                                              @RequestBody Map<String, Object> payload) {
        checkFinanceAccess(resource);
        return Result.ok(crudService.create(resource, payload));
    }

    @PutMapping("/{resource}/{id}")
    public Result<Map<String, Object>> update(@PathVariable String resource,
                                              @PathVariable long id,
                                              @RequestBody Map<String, Object> payload) {
        checkFinanceAccess(resource);
        return Result.ok(crudService.update(resource, id, payload));
    }

    @DeleteMapping("/{resource}/{id}")
    public Result<Void> delete(@PathVariable String resource, @PathVariable long id) {
        checkFinanceAccess(resource);
        crudService.delete(resource, id);
        return Result.ok();
    }
}
