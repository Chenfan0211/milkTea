package com.wuling.finance.controller;

import com.wuling.auth.service.AdminRbacGuard;
import com.wuling.common.api.PageResult;
import com.wuling.common.api.Result;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.service.PromotionDividendFundingService;
import com.wuling.finance.service.WithdrawalService;
import com.wuling.promotion.PromotionIdentityService;
import com.wuling.security.CurrentUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class PromotionFinanceController {
    private final JdbcTemplate jdbc;
    private final PromotionIdentityService identities;
    private final WithdrawalService withdrawals;
    private final AdminRbacGuard guard;
    private final PromotionDividendFundingService dividendFunding;

    public PromotionFinanceController(JdbcTemplate jdbc, PromotionIdentityService identities,
                                      WithdrawalService withdrawals, AdminRbacGuard guard,
                                      PromotionDividendFundingService dividendFunding) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.withdrawals = withdrawals;
        this.guard = guard;
        this.dividendFunding = dividendFunding;
    }

    @GetMapping("/api/v1/app/promotion/finance/summary")
    public Result<Map<String, Object>> summary() {
        Long subject = subject(false);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("subjectId", subject);
        result.put("availableBalance", 0L); result.put("frozenBalance", 0L);
        result.put("withdrawableBalance", 0L);
        result.put("pendingChannelAmount", 0L);
        result.put("totalIncome", 0L); result.put("totalWithdrawn", 0L);
        result.put("commissionIncome", 0L); result.put("regionIncome", 0L); result.put("dividendIncome", 0L);
        if (subject != null) {
            List<Map<String, Object>> rows = jdbc.queryForList("select available_balance as availableBalance,frozen_balance as frozenBalance,total_income as totalIncome,total_withdrawn as totalWithdrawn from subject_account where subject_id=? and deleted=0", subject);
            if (!rows.isEmpty()) result.putAll(rows.get(0));
            result.put("withdrawableBalance",withdrawals.promotionWithdrawable(subject));
            List<WithdrawalService.ChannelBalance> channels = withdrawals.channelBalances(subject,true);
            result.put("channels",channels);
            long disabled = channels.stream().filter(c -> !c.enabled()).mapToLong(WithdrawalService.ChannelBalance::availableAmount).sum();
            result.put("disabledChannelAmount",disabled);
            result.put("pendingChannelAmount",Math.max(0L,((Number)result.get("availableBalance")).longValue()-((Number)result.get("withdrawableBalance")).longValue()));
            result.put("commissionIncome", income(subject, "PROMOTION_COMMISSION"));
            result.put("regionIncome", income(subject, "PROMOTION_REGION"));
            result.put("dividendIncome", income(subject, "PROMOTION_DIVIDEND"));
        }
        return Result.ok(result);
    }

    private long income(long subject, String type) {
        Long amount = jdbc.queryForObject("select coalesce(sum(change_amount),0) from fund_flow where subject_id=? and biz_type=? and deleted=0", Long.class, subject, type);
        long value = amount == null ? 0L : amount;
        if ("PROMOTION_COMMISSION".equals(type) || "PROMOTION_REGION".equals(type)) {
            String col = "PROMOTION_COMMISSION".equals(type) ? "commission_refund" : "region_refund";
            Long refunded=jdbc.queryForObject("select coalesce(sum(r."+col+"),0) from promotion_refund_posting r join split_snapshot s on s.order_id=r.order_id where s.promotion_owner_subject_id=? and s.deleted=0",Long.class,subject);
            value-=refunded==null?0L:refunded;
        }
        return value;
    }

    @GetMapping("/api/v1/app/promotion/finance/flows")
    public Result<PageResult<Map<String, Object>>> flows(@RequestParam(defaultValue="1") long current,
                                                         @RequestParam(defaultValue="20") long size) {
        Long subject = subject(false);
        if (subject == null) return Result.ok(PageResult.of(List.of(), current, size, 0));
        return Result.ok(page("select id,type,direction,amount,balance_after as balanceAfter,order_no as orderNo,remark,biz_type as bizType,create_time as createTime from fund_flow where subject_id=? and deleted=0",
                List.of(subject), current, size, "order by id desc"));
    }

    private static final String DETAIL_COLUMNS = "d.id,d.user_id as userId,d.subject_id as subjectId,d.tier,d.rate_bps as rateBps,"
            + "coalesce((select a.performance from promotion_dividend_adjustment a where a.detail_id=d.id order by a.id desc limit 1),d.performance) as performance,"
            + "coalesce((select a.amount from promotion_dividend_adjustment a where a.detail_id=d.id order by a.id desc limit 1),d.amount) as amount,d.amount as originalAmount,"
            + "coalesce((select a.wx_amount from promotion_dividend_adjustment a where a.detail_id=d.id order by a.id desc limit 1),d.wx_amount) as wxAmount,"
            + "coalesce((select a.yeepay_amount from promotion_dividend_adjustment a where a.detail_id=d.id order by a.id desc limit 1),d.yeepay_amount) as yeepayAmount,"
            + "coalesce((select a.other_amount from promotion_dividend_adjustment a where a.detail_id=d.id order by a.id desc limit 1),d.other_amount) as otherAmount";
    private static final String BATCH_COLUMNS = "id,stat_date as statDate,paid_amount as paidAmount,platform_amount as platformAmount,base_amount as baseAmount,total_amount as totalAmount,status,create_time as createTime";

    @GetMapping("/api/v1/app/promotion/finance/dividends")
    public Result<PageResult<Map<String,Object>>> dividends(@RequestParam(defaultValue="1") long current,
                                                            @RequestParam(defaultValue="20") long size) {
        PageResult<Map<String,Object>> result=page("select " + DETAIL_COLUMNS + ",b.stat_date as statDate,b.status from promotion_dividend_detail d join promotion_dividend_batch b on b.id=d.batch_id where d.user_id=?",
                List.of(CurrentUser.require()), current, size, "order by statDate desc");
        result.getRecords().forEach(this::fundingStatus);
        return Result.ok(result);
    }

    @GetMapping("/api/v1/app/promotion/finance/withdrawals")
    public Result<PageResult<Map<String,Object>>> withdrawalList(@RequestParam(defaultValue="1") long current,
                                                                 @RequestParam(defaultValue="20") long size) {
        Long subject = subject(false);
        if (subject == null) return Result.ok(PageResult.of(List.of(),current,size,0));
        return Result.ok(page("select id,withdraw_no as withdrawNo,amount,fee,actual_received_amount as actualReceivedAmount,fund_channel as fundChannel,status,apply_time as applyTime,create_time as createTime,failure_reason as failureReason from withdrawal where deleted=0 and subject_id=? and user_id=? and role_type='PROMOTER'",
                List.of(subject,CurrentUser.require()),current,size,"order by id desc"));
    }

    public record WithdrawRequest(Long amount, String clientRequestId, String fundChannel) {
        public WithdrawRequest(Long amount, String clientRequestId) { this(amount, clientRequestId, null); }
    }

    @PostMapping("/api/v1/app/promotion/finance/withdraw")
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Result<Withdrawal> withdraw(@RequestBody WithdrawRequest request) {
        Long user = CurrentUser.require();
        if (request == null || request.amount() == null || request.amount() <= 0 || request.clientRequestId() == null
                || request.clientRequestId().isBlank() || request.clientRequestId().length() > 64) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "提现金额或请求编号无效");
        }
        Long subject = subject(false);
        if (subject == null) throw new BusinessException(ResultCode.BAD_REQUEST, "暂无可提现收益");
        return Result.ok(withdrawals.apply(user, subject, "PROMOTER", request.amount(), request.fundChannel(), request.clientRequestId()));
    }

    @GetMapping("/api/v1/admin/promotion/finance/accounts")
    public Result<PageResult<Map<String,Object>>> accounts(@RequestParam(defaultValue="1") long current,
                                                           @RequestParam(defaultValue="20") long size,
                                                           @RequestParam(required=false) String search) {
        guard.assertMenuAccess("finance_account", "推广收益账户");
        String sql = "select p.user_id as userId,p.subject_id as subjectId,u.nick_name as nickName,a.available_balance as availableBalance,a.frozen_balance as frozenBalance,a.total_income as totalIncome,a.total_withdrawn as totalWithdrawn "
                + "from promotion_subject p join app_user u on u.id=p.user_id join subject_account a on a.subject_id=p.subject_id where a.deleted=0";
        List<Object> args = new ArrayList<>();
        if (search != null && !search.isBlank()) { sql += " and (u.nick_name like ? or cast(p.user_id as char)=? or cast(p.subject_id as char)=?)"; args.add("%" + search.trim() + "%"); args.add(search.trim()); args.add(search.trim()); }
        PageResult<Map<String,Object>> result=page(sql,args,current,size,"order by p.user_id desc");
        result.getRecords().forEach(row->{
            long withdrawable=withdrawals.promotionWithdrawable(((Number)row.get("subjectId")).longValue());
            row.put("withdrawableBalance",withdrawable);
            List<WithdrawalService.ChannelBalance> channels=withdrawals.channelBalances(((Number)row.get("subjectId")).longValue(),true);
            row.put("channels",channels);
            row.put("disabledChannelAmount",channels.stream().filter(c->!c.enabled()).mapToLong(WithdrawalService.ChannelBalance::availableAmount).sum());
            row.put("pendingChannelAmount",Math.max(0L,((Number)row.get("availableBalance")).longValue()-withdrawable));
        });
        return Result.ok(result);
    }

    @GetMapping("/api/v1/admin/promotion/finance/dividends")
    public Result<PageResult<Map<String,Object>>> batches(@RequestParam(defaultValue="1") long current,
                                                          @RequestParam(defaultValue="20") long size,
                                                          @RequestParam(required=false) String search) {
        guard.assertMenuAccess("finance_account", "每日加权分红");
        String sql = "select " + BATCH_COLUMNS + " from promotion_dividend_batch";
        List<Object> args = new ArrayList<>();
        if (search != null && !search.isBlank()) { sql += " where cast(stat_date as char)=? or cast(id as char)=?"; args.add(search.trim()); args.add(search.trim()); }
        return Result.ok(page(sql,args,current,size,"order by stat_date desc"));
    }

    @GetMapping("/api/v1/admin/promotion/finance/dividends/{id}")
    public Result<Map<String,Object>> batch(@PathVariable long id) {
        guard.assertMenuAccess("finance_account", "每日加权分红");
        List<Map<String,Object>> rows = jdbc.queryForList("select " + BATCH_COLUMNS + " from promotion_dividend_batch where id=?", id);
        if (rows.isEmpty()) throw new BusinessException(ResultCode.NOT_FOUND, "日分红批次不存在");
        Map<String,Object> result = new LinkedHashMap<>(rows.get(0));
        List<Map<String,Object>> details=jdbc.queryForList("select " + DETAIL_COLUMNS + " from promotion_dividend_detail d where d.batch_id=? order by d.tier,d.user_id", id);
        details.forEach(row -> {
            row.put("status", result.get("status"));
            fundingStatus(row);
        });
        result.put("details", details);
        result.put("adjustments", jdbc.queryForList("select a.*,d.user_id as userId from promotion_dividend_adjustment a join promotion_dividend_detail d on d.id=a.detail_id where a.batch_id=? order by a.id",id));
        result.put("fundRequests", dividendFunding.requestsForBatch(id));
        return Result.ok(result);
    }

    private void fundingStatus(Map<String,Object> row) {
        long detailId = ((Number)row.get("id")).longValue();
        applyFundingStatus(row, dividendFunding.confirmedForDetail(detailId), dividendFunding.pendingReturnForDetail(detailId));
    }

    static void applyFundingStatus(Map<String,Object> row, long confirmed, long pendingReturn) {
        long yeepay = ((Number)row.get("yeepayAmount")).longValue();
        long other = ((Number)row.get("otherAmount")).longValue();
        long confirmedAmount = Math.max(0L, Math.min(yeepay, confirmed));
        long pending = "SETTLED".equals(row.get("status"))
                ? Math.addExact(yeepay - confirmedAmount, other)
                : ((Number)row.get("amount")).longValue();
        row.put("yeepayConfirmedAmount", confirmedAmount);
        row.put("pendingChannelAmount",pending);
        row.put("pendingReturnAmount",Math.max(0L,pendingReturn));
        row.put("fundingStatus",pendingReturn>0?"RETURN_PENDING":pending>0?"PENDING_CHANNEL":"AVAILABLE");
    }

    private Long subject(boolean create) {
        Object value = identities.account(CurrentUser.require(), create).get("subjectId");
        return value == null ? null : ((Number) value).longValue();
    }

    private PageResult<Map<String, Object>> page(String sql, List<?> args, long current, long size, String order) {
        long page = Math.max(1, current), limit = Math.max(1, Math.min(size, 100));
        Long count = jdbc.queryForObject("select count(*) from (" + sql + ") q", Long.class, args.toArray());
        List<Object> query = new ArrayList<>(args); query.add((page - 1) * limit); query.add(limit);
        return PageResult.of(jdbc.queryForList(sql + " " + order + " limit ?,?", query.toArray()), page, limit, count == null ? 0L : count);
    }
}
