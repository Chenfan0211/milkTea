package com.wuling.finance.service;

import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.finance.port.SignedYeepayFundsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 易宝已清算储值充值真实归集到平台商余额；先提交幂等请求，再核对渠道明细。 */
@Service
public class StoredValueRechargeCollectionService {
    private static final Logger log = LoggerFactory.getLogger(StoredValueRechargeCollectionService.class);
    private final JdbcTemplate jdbc;
    private final RestClient trade;
    private final YeepayConfigReader config;
    private final TransactionTemplate transactions;
    private final boolean enabled;
    @Value("${app.pay.callback-secret:}") private String callbackSecret;

    public StoredValueRechargeCollectionService(JdbcTemplate jdbc, @Qualifier("internalRestClient") RestClient trade,
                                                YeepayConfigReader config, PlatformTransactionManager manager,
                                                @Value("${app.pay.yeepay.channel:}") String channel) {
        this.jdbc = jdbc;
        this.trade = trade;
        this.config = config;
        this.enabled = "yeepay".equalsIgnoreCase(channel);
        this.transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public void clearingSucceeded(String orderNo) {
        if (!orderNo.startsWith("CZ")) return;
        // 不依赖支付回调先后；真正提交前仍要核对已付款批次和原商编。
        jdbc.update("insert ignore into stored_value_recharge_collect(source_no,status) values(?,'PENDING')", orderNo);
        jdbc.update("update stored_value_recharge_collect set status='PENDING',next_retry_at=current_timestamp where source_no=? and status='AWAITING_CLEARING'", orderNo);
    }

    @Scheduled(cron = "${app.stored-value.collect-cron:10 */1 * * * ?}")
    public void collectPending() {
        if (!enabled) return;
        // 即使清算通知一次都未到达，定时主动查原订单清算状态；不靠回调先后顺序。
        jdbc.update("insert ignore into stored_value_recharge_collect(source_no,status) select l.source_no,'AWAITING_CLEARING' from stored_value_funding_lot l "
                + "left join stored_value_recharge_collect c on c.source_no=l.source_no where l.source_channel='YEEPAY' and c.source_no is null order by l.id limit 500");
        for (String orderNo : jdbc.queryForList("select c.source_no from stored_value_recharge_collect c join stored_value_funding_lot l on l.source_no=c.source_no "
                + "where l.source_channel='YEEPAY' and c.status in ('AWAITING_CLEARING','PENDING','PROCESSING','FAIL','SUCCESS','REVIEW') "
                + "and c.next_retry_at<=current_timestamp order by c.next_retry_at,c.source_no limit 100", String.class)) {
            try { collect(orderNo); }
            catch (RuntimeException ex) { log.warn("储值充值归集待核实 orderNo={}", orderNo); }
            // 没有可提交凭证的订单也有下次时间，防止占满队列首批。
            jdbc.update("update stored_value_recharge_collect set next_retry_at=? where source_no=? and next_retry_at<=current_timestamp",
                    LocalDateTime.now().plusMinutes(2), orderNo);
        }
    }

    record Request(String orderNo, String requestNo, String merchant, long amount, boolean submit,
                   String token, String proof, String batch) { }

    void collect(String orderNo) {
        var saved = jdbc.queryForList("select c.request_no,r.status as request_status from stored_value_recharge_collect c "
                + "left join stored_value_recharge_collect_request r on CAST(r.request_no AS BINARY(256))=CAST(c.request_no AS BINARY(256)) where c.source_no=?", orderNo);
        if (saved.isEmpty()) return;
        Long verifiedAmount = saved.get(0).get("request_no") == null || "FAIL".equals(saved.get(0).get("request_status"))
                ? verifyClearing(orderNo) : null;
        Request request = transactions.execute(tx -> claim(orderNo, verifiedAmount));
        if (request == null) return;
        Map<String, Object> payload = Map.of("orderId", orderNo, "merchantNo", request.merchant(), "divideRequestId", request.requestNo());
        Map<?, ?> response;
        if (request.submit()) {
            var body = new java.util.HashMap<>(payload);
            body.put("receivers", List.of(Map.of("ledgerNo", request.merchant(), "amountFen", request.amount(), "description", "储值本金归集")));
            response = SignedYeepayFundsClient.post(trade,callbackSecret,"/internal/yeepay/divide",body);
        } else {
            response = SignedYeepayFundsClient.post(trade,callbackSecret,"/internal/yeepay/divide/query",payload);
        }
        transactions.executeWithoutResult(tx -> complete(request, response));
    }

    private void complete(Request request, Map<?,?> response) {
        var rows = jdbc.queryForList("select request_no,channel_no,detail_no from stored_value_recharge_collect where source_no=? for update", request.orderNo());
        if (rows.isEmpty() || !request.requestNo().equals(rows.get(0).get("request_no"))) return;
        boolean verifiedQuery = !request.submit() && response != null && Boolean.TRUE.equals(response.get("supported"));
        String status = "PROCESSING", detail = null, batch = null, error = null;
        if (request.proof() != null) {
            // 原成功凭证永不被未知查询删除，明确反转或明细不符则停止新支出。
            status = "SUCCESS";
            detail = request.proof(); batch = request.batch();
        }
        String matched = request.submit() || verifiedQuery ? matchedDetail(response, request.merchant(), request.amount()) : null;
        String confirmedBatch = response!=null && response.get("uniqueDivideNo") instanceof String no && !no.isBlank() ? no : null;
        if (matched != null && confirmedBatch != null) {
            String currentBatch = confirmedBatch;
            if (detail != null && (!detail.equals(matched) || !java.util.Objects.equals(batch,currentBatch))) {
                status = "REVIEW"; error = "原成功归集凭证与渠道明细不一致";
            } else {
                status = "SUCCESS"; detail = matched; batch = currentBatch;
            }
        } else if (verifiedQuery && terminalFailure(response,request.merchant(),request.amount())) {
            if (detail != null) { status = "REVIEW"; error = "原成功归集渠道结果反转"; }
            else { status = "FAIL"; error = "渠道查询确认归集失败"; }
        } else if (verifiedQuery && ("SUCCESS".equals(response.get("status")) || "FAIL".equals(response.get("status")))) {
            status = "REVIEW"; error = "渠道归集明细未核实或状态冲突";
        } else {
            // 查询不可用、网络未知或受理失败均不得更换原请求号。
            var oldStatus = jdbc.queryForObject("select status from stored_value_recharge_collect_request where request_no=?", String.class, request.requestNo());
            if ("REVIEW".equals(oldStatus)) status = "REVIEW";
        }
        LocalDateTime retry = LocalDateTime.now().plusMinutes("SUCCESS".equals(status) ? 720 : "FAIL".equals(status) ? 5 : 2);
        if (jdbc.update("update stored_value_recharge_collect_request set status=?,channel_no=?,detail_no=?,error_message=?,next_retry_at=?,"
                        + "claim_token=null,lease_until=null,last_check_time=current_timestamp where request_no=? and claim_token=?",
                status,batch,detail,error,retry,request.requestNo(),request.token()) != 1) return;
        jdbc.update("update stored_value_recharge_collect set status=?,channel_no=?,detail_no=?,next_retry_at=? where source_no=? and request_no=?",
                status,batch,detail,retry,request.orderNo(),request.requestNo());
    }

    private static boolean terminalFailure(Map<?,?> response,String merchant,long amount) {
        if (!"FAIL".equals(response.get("status")) || !(response.get("details") instanceof List<?> details) || details.size()!=1
                || !(details.get(0) instanceof Map<?,?> detail) || !merchant.equals(detail.get("ledgerNo")) || !"FAIL".equals(detail.get("status"))) return false;
        try {
            return new BigDecimal(String.valueOf(detail.get("amount"))).movePointRight(2).longValueExact()==amount;
        } catch(ArithmeticException | NumberFormatException ex) { return false; }
    }

    private Long verifyClearing(String orderNo) {
        var rows = rechargeEvidence(orderNo);
        if (rows.size() != 1) return null;
        var source = rows.get(0);
        String merchant = (String)source.get("merchant_no");
        if (merchant == null || merchant.isBlank() || !merchant.equals(config.platformMerchantNo())) return null;
        Map<?,?> result = SignedYeepayFundsClient.post(trade,callbackSecret,"/internal/yeepay/stored-value/clearing/query",Map.of("orderNo", orderNo,
                "merchantNo", merchant, "transactionId", source.get("transaction_id"), "amount", source.get("amount")));
        if (result == null || !Boolean.TRUE.equals(result.get("confirmed")) || !(result.get("availableAmount") instanceof Number amount)) return null;
        return amount.longValue() > 0 ? amount.longValue() : null;
    }

    private Request claim(String orderNo, Long verifiedAmount) {
        var rows = jdbc.queryForList("select * from stored_value_recharge_collect where source_no=? for update", orderNo);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        if (row.get("request_no") != null) {
            var history = jdbc.queryForList("select * from stored_value_recharge_collect_request where request_no=? for update", row.get("request_no"));
            if (history.size() != 1) return null;
            var prior = history.get(0);
            if (!"FAIL".equals(prior.get("status"))) return claimExisting(row, prior);
            // 仅有渠道查询的确定失败记录才能追加号码；不覆盖失败单和原商编。
            if (row.get("next_retry_at") instanceof Timestamp retry && retry.toLocalDateTime().isAfter(LocalDateTime.now())) return null;
        }
        if (verifiedAmount == null) return null;
        var evidence = rechargeEvidence(orderNo);
        if (evidence.size() != 1) return null;
        var source = evidence.get(0);
        String merchant = (String)source.get("merchant_no");
        if (merchant == null || merchant.isBlank() || !merchant.equals(config.platformMerchantNo())) return null;
        long amount = verifiedAmount;
        if (amount <= 0 || amount > ((Number)source.get("amount")).longValue()) return null;
        String requestNo = row.get("request_no") == null ? "SVRC-" + orderNo : "SVRC-" + UUID.randomUUID().toString().replace("-", "");
        if (requestNo.length() > 64) throw new IllegalStateException("储值归集单号过长");
        String token = UUID.randomUUID().toString();
        LocalDateTime lease = LocalDateTime.now().plusMinutes(2);
        jdbc.update("insert into stored_value_recharge_collect_request(source_no,request_no,merchant_no,amount,status,claim_token,lease_until,last_submit_time,next_retry_at,attempt_count) "
                + "values(?,?,?,?,'PROCESSING',?,?,current_timestamp,?,1)", orderNo,requestNo,merchant,amount,token,lease,lease);
        if (jdbc.update("update stored_value_recharge_collect set status='PROCESSING',request_no=?,merchant_no=?,amount=?,next_retry_at=? where source_no=?",
                requestNo, merchant, amount, lease, orderNo) != 1) throw new IllegalStateException("归集请求未能绑定原充值单");
        return new Request(orderNo, requestNo, merchant, amount, true,token,null,null);
    }

    private Request claimExisting(Map<String,Object> row, Map<String,Object> prior) {
        String requestNo = (String)prior.get("request_no");
        String token = UUID.randomUUID().toString();
        LocalDateTime lease = LocalDateTime.now().plusMinutes(2);
        if (jdbc.update("update stored_value_recharge_collect_request set claim_token=?,lease_until=?,next_retry_at=?,attempt_count=attempt_count+1 "
                        + "where request_no=? and next_retry_at<=current_timestamp and (lease_until is null or lease_until<=current_timestamp)",
                token,lease,lease,requestNo) != 1) return null;
        jdbc.update("update stored_value_recharge_collect set next_retry_at=? where source_no=?",lease,row.get("source_no"));
        return new Request((String)row.get("source_no"),requestNo,(String)prior.get("merchant_no"),((Number)prior.get("amount")).longValue(),false,
                token,(String)prior.get("detail_no"),(String)prior.get("channel_no"));
    }

    private List<Map<String,Object>> rechargeEvidence(String orderNo) {
        return jdbc.queryForList("select l.amount,l.merchant_no,l.transaction_id from stored_value_funding_lot l join stored_value_order o on CAST(o.order_no AS BINARY(512))=CAST(l.source_no AS BINARY(512)) "
                + "where l.source_no=? and l.source_channel='YEEPAY' and o.pay_status='PAID' and CAST(o.transaction_id AS BINARY(512))=CAST(l.transaction_id AS BINARY(512)) and exists("
                + "select 1 from payment p where p.biz_type='STORED_VALUE' and p.order_no=o.order_no and p.channel='YEEPAY' and p.standard_status='PAID' "
                + "and CAST(p.transaction_id AS BINARY(512))=CAST(l.transaction_id AS BINARY(512)) and p.amount=l.amount and p.deleted=0 and (p.fund_merchant_no is null or CAST(p.fund_merchant_no AS BINARY(256))=CAST(l.merchant_no AS BINARY(256))))", orderNo);
    }

    static String matchedDetail(Map<?, ?> response, String merchant, long amount) {
        if (response == null || !"SUCCESS".equals(response.get("status")) || !(response.get("details") instanceof List<?> details)
                || details.size() != 1) return null;
        String result = null;
        for (Object raw : details) {
            if (!(raw instanceof Map<?, ?> detail) || !merchant.equals(detail.get("ledgerNo"))) continue;
            String status = java.util.Objects.toString(detail.get("status"), "");
            if (!status.isBlank() && !"SUCCESS".equals(status)) continue;
            try {
                if (new BigDecimal(String.valueOf(detail.get("amount"))).movePointRight(2).longValueExact() != amount) continue;
            } catch (ArithmeticException | NumberFormatException failure) { continue; }
            if (result != null || !(detail.get("divideDetailNo") instanceof String no) || no.isBlank()) return null;
            result = no;
        }
        return result;
    }
}
