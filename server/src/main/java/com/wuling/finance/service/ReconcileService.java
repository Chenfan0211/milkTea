package com.wuling.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wuling.common.alert.AlertChannel;
import com.wuling.finance.entity.ReconcileIssue;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.entity.SplitSnapshot;
import com.wuling.finance.mapper.ReconcileIssueMapper;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.mapper.SplitSnapshotMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 资金对账服务（第 8 期）。
 *
 * <p>背景：第 6 期把分账/冲正改为 MQ 事件后，资金链路变成<b>最终一致</b>。
 * 若消息丢失或进入死信，会出现「业务已完成但账目未动」的静默不一致 ——
 * 没有任何机制会发现。本服务就是对这一风险的兜底。
 *
 * <p>检查项：
 * <ol>
 *   <li><b>完成后未分账</b>：订单状态为 COMPLETED，但 split_snapshot 无记录；</li>
 *   <li><b>退款后未冲正</b>：订单为 CANCELED 且 refund_status=REFUNDED，但仍有 PENDING 的 settlement_record；</li>
 *   <li><b>分账金额不一致</b>：快照全部分账方之和 ≠ 订单实付金额。</li>
 * </ol>
 *
 * <p><b>核心原则：只发现、不自动改账</b>。
 * 资金修复涉及多方账目（平台/门店/渠道/投资人/供应商/团长），
 * 自动修改的风险高于人工介入。因此本服务只写入 reconcile_issue 并告警，
 * 由人工确认后再决定是否补偿。
 *
 * <p>幂等：同一 (issueType, orderNo) 在 OPEN 状态下不重复记录，
 * 避免每小时对账产生大量重复告警。
 */
@Service
public class ReconcileService {

    private static final Logger log = LoggerFactory.getLogger(ReconcileService.class);

    /** 视为"已消费"的订单状态（四态中的 COMPLETED） */
    private static final String CONSUMED_STATUS = "COMPLETED";

    private final JdbcTemplate jdbcTemplate;
    private final SplitSnapshotMapper splitSnapshotMapper;
    private final SettlementRecordMapper settlementRecordMapper;
    private final ReconcileIssueMapper reconcileIssueMapper;
    /** 第 9 期：告警通道（当前为日志通道，可插拔） */
    private final AlertChannel alertChannel;
    private FundingReconcileService fundingReconcile;

    @org.springframework.beans.factory.annotation.Autowired
    public void setFundingReconcile(FundingReconcileService fundingReconcile) {
        this.fundingReconcile = fundingReconcile;
    }

    public ReconcileService(JdbcTemplate jdbcTemplate,
                            SplitSnapshotMapper splitSnapshotMapper,
                            SettlementRecordMapper settlementRecordMapper,
                            ReconcileIssueMapper reconcileIssueMapper,
                            AlertChannel alertChannel) {
        this.jdbcTemplate = jdbcTemplate;
        this.splitSnapshotMapper = splitSnapshotMapper;
        this.settlementRecordMapper = settlementRecordMapper;
        this.reconcileIssueMapper = reconcileIssueMapper;
        this.alertChannel = alertChannel;
    }

    /**
     * 执行一轮对账。
     *
     * @return 本轮发现的问题数（新增，不含已存在的 OPEN 项）
     */
    public int reconcile() {
        int found = 0;
        found += checkMissingSplit();
        found += checkMissingReverse();
        found += checkSplitAmountMismatch();
        if (fundingReconcile != null) found += fundingReconcile.scan();
        if (found > 0) {
            log.error("对账发现 {} 处资金不一致，请立即核查 reconcile_issue 表", found);
            // 第 9 期：通过告警通道通知（CRITICAL 级别，需立即人工介入）
            alertChannel.send(AlertChannel.Level.CRITICAL,
                    "对账发现资金不一致",
                    "本轮新增 " + found + " 处异常，请核查 reconcile_issue 表并处理",
                    null);
        }
        return found;
    }

    /**
     * 检查项 1：已完成但无分账快照。
     *
     * <p>这是 MQ 分账事件丢失的典型症状：门店已放行、订单已消费，
     * 但没有任何一方收到钱。
     */
    private int checkMissingSplit() {
        // 已完成订单，且不存在分账快照
        String sql = "select o.order_no, o.paid_amount from orders o "
                + "left join split_snapshot s on s.order_id = o.id and s.deleted = 0 "
                + "where o.deleted = 0 and o.status = ? "
                + "and s.id is null "
                + "limit 500";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, CONSUMED_STATUS);

        int count = 0;
        for (Map<String, Object> row : rows) {
            String orderNo = (String) row.get("order_no");
            long paid = toLong(row.get("paid_amount"));
            if (recordOnce(ReconcileIssue.TYPE_MISSING_SPLIT, orderNo,
                    "无分账快照", "应有五方分账快照", paid)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 检查项 2：已退款但未冲正。
     *
     * <p>退款冲正消息丢失的症状：订单已取消并退款成功给用户，
     * 但各方台账仍挂着 PENDING（钱还没从待结算中扣回，存在重复结算风险）。
     */
    private int checkMissingReverse() {
        String sql = "select distinct o.order_no, o.paid_amount from orders o "
                + "join settlement_record r on r.order_id = o.id and r.deleted = 0 "
                + "where o.deleted = 0 and o.status in ('CANCELED','REFUNDED') and o.refund_status = 'REFUNDED' and r.status in ('PENDING','SETTLEABLE','SETTLED','FROZEN') and (r.amount<>0 or r.status='PENDING') "
                + "limit 500";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);

        int count = 0;
        for (Map<String, Object> row : rows) {
            String orderNo = (String) row.get("order_no");
            long paid = toLong(row.get("paid_amount"));
            if (recordOnce(ReconcileIssue.TYPE_MISSING_REVERSE, orderNo,
                    "退款后仍有未关闭结算", "CANCELED", paid)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 检查项 3：分账全部分佣方之和与实付不一致。
     *
     * <p>虽在 executeSplit 中已有 total_check 标记，但那是写入时的自检。
     * 对账是独立复核，能发现写入后数据被改动等异常。
     */
    private int checkSplitAmountMismatch() {
        String sql = "select s.order_no, s.snapshot_no, coalesce(s.funding_paid_amount,s.promotion_paid_amount,o.paid_amount) as paid_amount, "
                + "(s.platform_amount + s.store_amount + s.channel_amount + s.investor_amount "
                + "+ s.supplier_amount + s.leader_amount + coalesce(s.promotion_commission,0) + coalesce(s.promotion_region_reward,0)) as parts "
                + "from split_snapshot s join orders o on o.id = s.order_id "
                + "where s.deleted = 0 and o.deleted = 0 "
                + "having parts <> paid_amount "
                + "limit 500";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);

        int count = 0;
        for (Map<String, Object> row : rows) {
            String orderNo = (String) row.get("order_no");
            long paid = toLong(row.get("paid_amount"));
            long parts = toLong(row.get("parts"));
            if (recordOnce(ReconcileIssue.TYPE_SPLIT_AMOUNT_MISMATCH, orderNo,
                    "分账合计=" + parts, "实付=" + paid, Math.abs(paid - parts))) {
                count++;
            }
        }
        return count;
    }

    /**
     * 记录一条对账异常（同一 orderNo + issueType 已有 OPEN 项则跳过）。
     *
     * @return true=本次新增记录
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean recordOnce(String issueType, String orderNo,
                              String systemValue, String expectedValue, long diffAmount) {
        return recordOnce(issueType, orderNo, null, systemValue, expectedValue, diffAmount);
    }

    /** 记录对账异常；退款相关异常额外以 refundNo 做幂等键。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean recordOnce(String issueType, String orderNo, String refundNo,
                              String systemValue, String expectedValue, long diffAmount) {
        LambdaQueryWrapper<ReconcileIssue> query = new LambdaQueryWrapper<ReconcileIssue>()
                .eq(ReconcileIssue::getIssueType, issueType)
                .eq(ReconcileIssue::getOrderNo, orderNo)
                .eq(ReconcileIssue::getStatus, ReconcileIssue.STATUS_OPEN);
        if (refundNo == null) {
            query.isNull(ReconcileIssue::getRefundNo);
        } else {
            query.eq(ReconcileIssue::getRefundNo, refundNo);
        }
        Long exists = reconcileIssueMapper.selectCount(query);
        if (exists != null && exists > 0) {
            return false;
        }
        ReconcileIssue issue = new ReconcileIssue();
        issue.setIssueType(issueType);
        issue.setOrderNo(orderNo);
        issue.setRefundNo(refundNo);
        issue.setSystemValue(systemValue);
        issue.setThirdValue(expectedValue);
        issue.setDiffAmount(diffAmount);
        issue.setFoundTime(LocalDateTime.now());
        issue.setStatus(ReconcileIssue.STATUS_OPEN);
        reconcileIssueMapper.insert(issue);
        log.warn("对账异常已记录 type={} orderNo={} system={} expected={} diff={}",
                issueType, orderNo, systemValue, expectedValue, diffAmount);
        return true;
    }

    /** 待处理异常列表 */
    public List<ReconcileIssue> openIssues() {
        return reconcileIssueMapper.selectList(new LambdaQueryWrapper<ReconcileIssue>()
                .eq(ReconcileIssue::getStatus, ReconcileIssue.STATUS_OPEN)
                .orderByDesc(ReconcileIssue::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public void requestRecheck(Long id,String reason,Long operatorId) {
        if (reason==null || reason.isBlank() || reason.length()>255 || operatorId==null) {
            throw new com.wuling.common.exception.BusinessException(com.wuling.common.api.ResultCode.BAD_REQUEST,"核查原因及操作人必须有效");
        }
        jdbcTemplate.queryForList("select id from reconcile_issue where id=? and deleted=0 for update",id);
        ReconcileIssue issue=reconcileIssueMapper.selectById(id);
        if (issue==null || !ReconcileIssue.STATUS_OPEN.equals(issue.getStatus()) || fundingReconcile==null || !fundingReconcile.requestRecheck(issue.getFundingKey())) {
            throw new com.wuling.common.exception.BusinessException(com.wuling.common.api.ResultCode.BAD_REQUEST,"当前异常没有可重新查询的原渠道请求");
        }
        jdbcTemplate.update("insert into fund_reconcile_action(issue_id,operator_id,action,previous_status,new_status,reason) values(?,?,?,?,?,?)",id,operatorId,"RECHECK","OPEN","OPEN",reason);
    }

    /** 处理异常（人工确认后调用） */
    @Transactional(rollbackFor = Exception.class)
    public ReconcileIssue resolve(Long id, String status) {
        return resolve(id,status,null,null,null);
    }

    @Transactional(rollbackFor = Exception.class)
    public ReconcileIssue resolve(Long id, String status, String proofNo, String reason, Long operatorId) {
        if (!List.of(ReconcileIssue.STATUS_RESOLVED, ReconcileIssue.STATUS_IGNORED).contains(status)) {
            throw new com.wuling.common.exception.BusinessException(com.wuling.common.api.ResultCode.BAD_REQUEST,"异常处理状态非法");
        }
        jdbcTemplate.queryForList("select id from reconcile_issue where id=? and deleted=0 for update",id);
        ReconcileIssue issue = reconcileIssueMapper.selectById(id);
        if (issue == null) {
            throw new com.wuling.common.exception.BusinessException(
                    com.wuling.common.api.ResultCode.NOT_FOUND, "对账异常不存在");
        }
        if (issue.getFundingKey() != null) {
            if (fundingReconcile == null || operatorId == null || proofNo == null || proofNo.isBlank() || proofNo.length()>128
                    || reason == null || reason.isBlank() || reason.length()>255
                    || !ReconcileIssue.STATUS_RESOLVED.equals(status) || fundingReconcile.outstanding(issue.getFundingKey())) {
                throw new com.wuling.common.exception.BusinessException(com.wuling.common.api.ResultCode.BAD_REQUEST,"资金异常仍待核证，须有实际处理凭证、原因及操作人");
            }
        }
        if (!ReconcileIssue.STATUS_OPEN.equals(issue.getStatus())) return issue;
        if (operatorId != null) {
            if (reason == null || reason.isBlank() || reason.length()>255) {
                throw new com.wuling.common.exception.BusinessException(com.wuling.common.api.ResultCode.BAD_REQUEST,"请填写有效处理原因");
            }
            jdbcTemplate.update("insert into fund_reconcile_action(issue_id,operator_id,action,previous_status,new_status,proof_no,reason) values(?,?,?,?,?,?,?)",
                    id,operatorId,"RESOLVE",issue.getStatus(),status,proofNo,reason);
        }
        issue.setStatus(status);
        reconcileIssueMapper.updateById(issue);
        log.info("对账异常已处理 id={} orderNo={} status={}", id, issue.getOrderNo(), status);
        return issue;
    }

    private long toLong(Object v) {
        return v == null ? 0L : Long.parseLong(String.valueOf(v));
    }
}
