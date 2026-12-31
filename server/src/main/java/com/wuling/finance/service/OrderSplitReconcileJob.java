package com.wuling.finance.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.mq.MqConstants;
import com.wuling.common.mq.event.OrderVerifiedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 独立于 Broker 是否送达，按订单原出站事件重放缺失的本地分账。 */
@Component
public class OrderSplitReconcileJob {
    private static final Logger log=LoggerFactory.getLogger(OrderSplitReconcileJob.class);
    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final ObjectMapper json;

    public OrderSplitReconcileJob(JdbcTemplate jdbc,LedgerService ledger,ObjectMapper json) {
        this.jdbc=jdbc;this.ledger=ledger;this.json=json;
    }

    @Scheduled(cron="25 */5 * * * *",zone="Asia/Shanghai")
    public void reconcile() {
        String sql="select o.id,o.order_no,o.order_type,o.paid_amount,o.funding_settlement_paid,o.promotion_settlement_paid,coalesce(t.attempt_count,0) attempt_count "
                + "from orders o left join fund_split_retry t on t.order_id=o.id where o.deleted=0 "
                + "and (o.status='COMPLETED' or (o.status in ('CANCELED','REFUNDED') and o.promotion_settlement_paid is not null)) "
                + "and not exists(select 1 from split_snapshot s where s.order_id=o.id and s.deleted=0) "
                + "and (t.next_retry_at is null or t.next_retry_at<=current_timestamp) order by case when exists(select 1 from event_outbox e where e.aggregate_id=o.order_no and e.event_type in ('ORDER_VERIFIED_SPLIT','MALL_ORDER_COMPLETED_SPLIT')) then 0 else 1 end,coalesce(t.next_retry_at,o.create_time),o.id limit 100";
        for (var order:jdbc.queryForList(sql)) {
            long orderId=number(order,"id");
            String orderNo=String.valueOf(order.get("order_no"));
            int attempt=Math.toIntExact(number(order,"attempt_count"));
            LocalDateTime next=LocalDateTime.now().plusMinutes(Math.min(120,5L<<Math.min(attempt,5)));
            jdbc.update("insert ignore into fund_split_retry(order_id,order_no) values(?,?)",orderId,orderNo);
            if (jdbc.update("update fund_split_retry set next_retry_at=?,attempt_count=attempt_count+1 where order_id=? and next_retry_at<=current_timestamp",next,orderId)!=1) continue;
            try {
                replay(order,orderId,orderNo);
                jdbc.update("delete from fund_split_retry where order_id=?",orderId);
            } catch (Exception ex) {
                String reason=ex.getMessage()==null?ex.getClass().getSimpleName():ex.getMessage();
                jdbc.update("update fund_split_retry set last_error=? where order_id=?",reason.substring(0,Math.min(255,reason.length())),orderId);
                log.warn("订单原分账事件补偿待核对 orderId={} orderNo={}",orderId,orderNo,ex);
            }
        }
    }

    private void replay(Map<String,Object> order,long orderId,String orderNo) throws Exception {
        Long existing=jdbc.queryForObject("select count(*) from split_snapshot where order_id=? and deleted=0",Long.class,orderId);
        if (existing!=null && existing>0) return;
        // 缺快照但已有账务，可能是历史数据不完整；禁止从头再发收益。
        Long evidence=jdbc.queryForObject("select (select count(*) from split_snapshot where order_id=?)+(select count(*) from settlement_record where order_id=?)+(select count(*) from fund_flow where order_id=? and biz_type in ('ORDER','PROMOTION_COMMISSION','PROMOTION_REGION'))",Long.class,orderId,orderId,orderId);
        if (evidence!=null && evidence>0) {
            Long completed=jdbc.queryForObject("select count(*) from split_snapshot where order_id=? and deleted=0",Long.class,orderId);
            if (completed!=null && completed>0) return;
            throw new IllegalStateException("原分账存在不完整账务证据，须先核证");
        }
        boolean mall="MALL".equals(order.get("order_type"));
        List<String> payloads=jdbc.queryForList("select payload from event_outbox where aggregate_id=? and event_type=? and routing_key=? order by id",
                String.class,orderNo,mall?"MALL_ORDER_COMPLETED_SPLIT":"ORDER_VERIFIED_SPLIT",MqConstants.FINANCE_SPLIT_ROUTING_KEY);
        if (payloads.isEmpty()) throw new IllegalStateException("原订单分账出站事件缺失，不可重建金额");
        JsonNode original=json.readTree(payloads.get(0));
        for (String payload:payloads) if (!original.equals(json.readTree(payload))) throw new IllegalStateException("原订单存在不一致的分账出站事件");
        OrderVerifiedEvent event=json.treeToValue(original,OrderVerifiedEvent.class);
        if (event.getLines()!=null && event.getLines().stream().anyMatch(l->l==null || l.getQuantity()==null || l.getCostPrice()==null || l.getPlatformCommission()==null)) {
            throw new IllegalStateException("历史原分账事件缺少商品件数或金额凭证，须先核对");
        }
        long expected=order.get("funding_settlement_paid")!=null?number(order,"funding_settlement_paid"):order.get("promotion_settlement_paid")==null?number(order,"paid_amount"):number(order,"promotion_settlement_paid");
        if (!Objects.equals(event.getOrderId(),orderId) || !orderNo.equals(event.getOrderNo()) || !Objects.equals(event.getPaidAmount(),expected)
                || mall!=Boolean.TRUE.equals(event.getMallOrder())) throw new IllegalStateException("原分账事件身份或实付金额与已提交订单不符");
        if (SplitLedgerDispatcher.apply(ledger,event)==null) {
            // 只有整单退款抢先完成、普通订单已无需入账时 Ledger 才返回 null。
            var rows=jdbc.queryForList("select id from orders where id=? and status in ('CANCELED','REFUNDED') and refund_status='REFUNDED' and promotion_settlement_paid is null",orderId);
            if (rows.isEmpty()) throw new IllegalStateException("分账补偿未形成有效快照");
        }
    }

    private static long number(Map<String,Object> row,String key) { return ((Number)row.get(key)).longValue(); }
}
