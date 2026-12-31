package com.wuling.finance.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.wuling.common.mq.MqConstants;
import com.wuling.common.mq.event.OrderRefundedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;

/** 恢复商城推广与新储值退款目标，按持久化到期时间公平重试。 */
@Component
public class PromotionRefundReconcileJob {
    private static final Logger log=LoggerFactory.getLogger(PromotionRefundReconcileJob.class);
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final ObjectMapper json;

    public PromotionRefundReconcileJob(JdbcTemplate jdbc,LedgerService ledger,ObjectMapper json) {
        this.jdbc=jdbc;this.ledger=ledger;this.json=json;
    }

    @Scheduled(cron="0 */5 * * * *",zone="Asia/Shanghai")
    public void reconcile() {
        // 历史退款表和新资金凭证表使用不同的排序规则：按完整退款号字节比较。
        // 原号为 VARCHAR(64)，256 字节覆盖全部 utf8mb4 字符，避免截断。
        String sql="select r.refund_no,r.order_no,r.order_id,r.amount,coalesce(t.attempt_count,0) attempt_count from refund r join orders o on o.id=r.order_id join split_snapshot s on s.order_id=o.id and s.deleted=0 "
                + "left join promotion_refund_posting p on cast(p.refund_no as binary(256))=cast(r.refund_no as binary(256)) left join fund_order_refund_target sv on cast(sv.refund_no as binary(256))=cast(r.refund_no as binary(256)) "
                + "left join fund_refund_retry t on cast(t.refund_no as binary(256))=cast(r.refund_no as binary(256)) where r.status='SUCCESS' and r.deleted=0 "
                + "and (t.next_retry_at is null or t.next_retry_at<=current_timestamp) and ((s.promotion_rule_version is not null "
                + "and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and cast(i.refund_no as binary(256))=cast(r.refund_no as binary(256)))) or (o.funding_settlement_paid is null and r.id>coalesce(o.promotion_settlement_refund_max_id,0))) and p.refund_no is null) or (s.promotion_rule_version is null "
                + "and sv.refund_no is null and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and cast(i.refund_no as binary(256))=cast(r.refund_no as binary(256)))) or (o.funding_settlement_paid is null and r.complete_time>=s.create_time)) and r.complete_time>=(select case when exists(select 1 from settlement_record sr where sr.order_id=o.id and sr.fund_channel='STORED_VALUE' and sr.deleted=0) then effective_time else order_refund_effective_time end from funding_hardening_cutover where id=1))) "
                + "order by coalesce(t.next_retry_at,r.create_time),r.id limit 100";
        for(Map<String,Object> task:jdbc.queryForList(sql)) {
            String refundNo=String.valueOf(task.get("refund_no"));
            int attempt=((Number)task.get("attempt_count")).intValue();
            LocalDateTime retryAt=LocalDateTime.now().plusMinutes(Math.min(120,5L << Math.min(attempt,5)));
            jdbc.update("insert ignore into fund_refund_retry(refund_no) values(?)",refundNo);
            if (jdbc.update("update fund_refund_retry set attempt_count=attempt_count+1,next_retry_at=? where refund_no=? and next_retry_at<=current_timestamp",retryAt,refundNo)!=1) continue;
            try {
                OrderRefundedEvent e=originalEvent(task,refundNo);
                RefundLedgerDispatcher.apply(ledger,e);
                Long posted=jdbc.queryForObject("select (select count(*) from promotion_refund_posting where refund_no=?)+(select count(*) from fund_order_refund_target where refund_no=?)",Long.class,refundNo,refundNo);
                if (posted==null || posted==0) throw new IllegalStateException("退款冲正未形成持久目标");
                jdbc.update("delete from fund_refund_retry where refund_no=?",refundNo);
            } catch(Exception ex) {
                jdbc.update("update fund_refund_retry set last_error=? where refund_no=?","退款目标补偿待核对",refundNo);
                log.warn("商城退款冲正补偿待重试 refundNo={}",refundNo,ex);
            }
        }
    }

    private OrderRefundedEvent originalEvent(Map<String,Object> task,String refundNo) throws Exception {
        String orderNo=String.valueOf(task.get("order_no"));
        JsonNode original=null;
        for (String payload:jdbc.queryForList("select payload from event_outbox where aggregate_id=? and event_type='ORDER_REFUNDED' and routing_key=? order by id",String.class,orderNo,MqConstants.FINANCE_REVERSE_ROUTING_KEY)) {
            JsonNode event=json.readTree(payload);
            if (!refundNo.equals(event.path("refundNo").asText())) continue;
            if (original!=null && !original.equals(event)) throw new IllegalStateException("同一退款单存在冲突的原出站事件");
            original=event;
        }
        if (original==null) throw new IllegalStateException("原退款冲正出站事件缺失");
        OrderRefundedEvent event=json.treeToValue(original,OrderRefundedEvent.class);
        if (!orderNo.equals(event.getOrderNo()) || event.getOrderId()!=null && !Objects.equals(event.getOrderId(),((Number)task.get("order_id")).longValue())
                || event.getRefundAmount()!=null && !Objects.equals(event.getRefundAmount(),((Number)task.get("amount")).longValue())) {
            throw new IllegalStateException("退款补偿事件与原退款单身份或金额不一致");
        }
        return event;
    }
}
