package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * 易宝自助结算（{@code /rest/v1.0/settle/self-settle/apply}）。
 *
 * <p><b>这是提现的最后一步</b>：把经营者子商户「待结算账户」的钱结算到其结算卡。
 *
 * <p><b>为什么必须是「自助结算」</b>：若子商户配成 T1 结算，分账到账后次日
 * 系统会自动打款到卡，<b>绕过平台运营审核</b>，「审核通过才出款」直接失效。
 * 这一项属于易宝侧配置，代码无法兜底，必须写进商务确认单。
 *
 * <p><b>异步语义</b>：接口返回 {@code code=000000} 只代表「已受理」，
 * 实际结果由「结算结果通知」回调或 {@code settle/records/query} 查询确认。
 */
@Service
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class YeepaySettleService {

    private static final Logger log = LoggerFactory.getLogger(YeepaySettleService.class);

    private static final String PATH_APPLY = "/rest/v1.0/settle/self-settle/apply";
    private static final String PATH_RECORDS = "/rest/v1.0/settle/records/query";
    private static final String PATH_BALANCE = "/rest/v1.0/settle/balance/query";

    private final YeepayApiClient apiClient;
    private final YeepayProperties properties;
    private final ObjectMapper objectMapper;

    public YeepaySettleService(YeepayApiClient apiClient,
                               YeepayProperties properties,
                               ObjectMapper objectMapper) {
        this.apiClient = apiClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 申请精确金额结算。AMOUNT 模式仅适用于已开通班次结算的商户。
     *
     * @param merchantNo      经营者子商户编号
     * @param settleRequestNo 结算请求号（唯一，幂等键，本项目用提现单号）
     */
    public SettleResult selfSettle(String merchantNo, String settleRequestNo, Long amountFen) {
        if (!properties.isAmountSettlementEnabled()) {
            return new SettleResult(false, null, null, "未确认易宝班次结算产品支持指定金额结算");
        }
        if (merchantNo == null || merchantNo.isBlank() || settleRequestNo == null || settleRequestNo.isBlank()
                || amountFen == null || amountFen <= 0) {
            return new SettleResult(false, null, null, "指定金额结算缺少必要参数");
        }
        Map<String, String> params = new HashMap<>();
        params.put("parentMerchantNo", properties.getMerchantNo());
        params.put("merchantNo", merchantNo);
        params.put("settleRequestNo", settleRequestNo);
        params.put("operatePeriod", "AMOUNT");
        params.put("settleAmount", BigDecimal.valueOf(amountFen, 2).toPlainString());
        params.put("notifyUrl", properties.notifyUrl("/api/v1/app/yeepay/notify/settle"));
        try {
            YopResponse response = apiClient.post(PATH_APPLY, params);
            JsonNode root = parse(response);
            String code = text(root, "code");
            if (!"000000".equals(code)) {
                String message = text(root, "message");
                log.warn("易宝结算受理结果待确认 merchantNo={} requestNo={} code={} msg={}",
                        merchantNo, settleRequestNo, code, message);
                return new SettleResult(true, null, "PROCESSING", "结算申请待查单确认（" + code + "）");
            }
            if (!merchantNo.equals(text(root, "merchantNo"))
                    || !settleRequestNo.equals(text(root, "settleRequestNo"))) {
                return new SettleResult(true, null, "PROCESSING", "结算受理响应与请求不一致，待查单确认");
            }
            return new SettleResult(true, text(root, "yeepayFlowNo"), "PROCESSING", null);
        } catch (Exception e) {
            log.error("易宝结算调用异常 merchantNo={} requestNo={} err={}",
                    merchantNo, settleRequestNo, e.getMessage());
            return new SettleResult(true, null, "PROCESSING", "结算请求结果待确认：" + e.getMessage());
        }
    }

    /** 兼容历史内部调用，但缺少指定金额时不发出结算请求。 */
    public SettleResult selfSettle(String merchantNo, String settleRequestNo) {
        return selfSettle(merchantNo, settleRequestNo, null);
    }

    /** 查询结算记录（补偿回调丢失）。 */
    public SettleQueryResult queryRecords(String merchantNo, String settleRequestNo) {
        if (merchantNo == null || merchantNo.isBlank() || settleRequestNo == null || settleRequestNo.isBlank()) return null;
        Map<String, String> params = new HashMap<>();
        params.put("parentMerchantNo", properties.getMerchantNo());
        params.put("merchantNo", merchantNo);
        params.put("settleRequestNo", settleRequestNo);
        try {
            YopResponse response = apiClient.get(PATH_RECORDS, params);
            JsonNode root = parse(response);
            if (!"000000".equals(text(root, "code")) || !merchantNo.equals(text(root, "merchantNo"))) return null;
            if ((text(root,"parentMerchantNo")!=null && !java.util.Objects.equals(properties.getMerchantNo(),text(root,"parentMerchantNo")))
                    || (text(root,"settleRequestNo")!=null && !settleRequestNo.equals(text(root,"settleRequestNo")))) return null;
            JsonNode records = root.path("settleRecordQueryDtos");
            // 按唯一请求号查单时必须唯一，避免错误合并另一个结算订单。
            if (!records.isArray() || records.size() != 1) return null;
            JsonNode record = records.get(0);
            if (text(record,"settleRequestNo")!=null && !settleRequestNo.equals(text(record,"settleRequestNo"))) return null;
            if (text(record, "summaryNo") == null || text(record, "summaryNo").isBlank()) return null;
            String status = text(record, "status");
            JsonNode details = record.path("settleRecordDetailsDtos");
            Long amountFen = null;
            Long actualReceivedFen = null;
            Long feeFen = null;
            if ("SUCCESS".equals(status)) {
                Long gross = yuanToFen(record, "settleAmount");
                Long real = yuanToFen(record, "realAmount");
                Long fee = yuanToFen(record, "realFee");
                if (gross == null || gross <= 0 || real == null || real <= 0 || fee == null || fee < 0
                        || gross != Math.addExact(real, fee) || !allDetailsSettled(details, real)) return null;
                amountFen = gross;
                actualReceivedFen = real;
                feeFen = fee;
            } else if ("SETTLE_FAIL".equals(status)) {
                // 部分到账或状态不明时不能整笔解冻。
                Long real = yuanToFen(record, "realAmount");
                Long fee = yuanToFen(record,"realFee");
                Long gross = yuanToFen(record,"settleAmount");
                if (gross==null || gross<=0 || real == null || real != 0L || fee==null || fee!=0L || !allDetailsFailed(details)) return null;
                amountFen=gross;
                actualReceivedFen=0L;
                feeFen=0L;
            }
            return new SettleQueryResult(status, text(record, "statusDesc"), amountFen, actualReceivedFen, feeFen, text(record,"summaryNo"));
        } catch (Exception e) {
            log.warn("查询易宝结算记录失败 merchantNo={} requestNo={} err={}",
                    merchantNo, settleRequestNo, e.getMessage());
            return null;
        }
    }

    @org.springframework.beans.factory.annotation.Value("${app.pay.callback-secret:}")
    private String payoutProofSecret;

    /** 易宝结算方向查询：仅接受唯一、全额、完整卡号和户名匹配的收款账户。 */
    public boolean settlementDirectionMatches(String merchant, String fingerprint, String accountName) {
        if (fingerprint == null || fingerprint.isBlank() || accountName == null || accountName.isBlank()) return false;
        try {
            JsonNode root = parse(apiClient.get("/rest/v1.0/settle/settle-way/query", Map.of("parentMerchantNo", properties.getMerchantNo(), "merchantNo",merchant)));
            if (!"000000".equals(text(root,"code")) || !merchant.equals(text(root,"merchantNo"))
                    || !properties.getMerchantNo().equals(text(root,"parentMerchantNo"))) return false;
            JsonNode ways = root.path("merchantSettleWayQueryDtos");
            if (!ways.isArray() || ways.size()!=1) return false;
            JsonNode way = ways.get(0);
            String verified = com.wuling.common.security.PayoutCardFingerprint.of(text(way,"bankCardNo"),payoutProofSecret);
            return fingerprint.equals(verified) && accountName.equals(text(way,"accountName"))
                    && new BigDecimal(way.path("settleRatio").asText()).compareTo(new BigDecimal("100")) == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean supportsAmountSettlement() { return properties.isAmountSettlementEnabled(); }

    boolean matchesParent(String originalParent) { return originalParent!=null && !originalParent.isBlank() && originalParent.equals(properties.getMerchantNo()); }
    String currentParentMerchantNo() { return properties.getMerchantNo(); }

    /** 查询待结算金额（对账用，不参与资金逻辑）。 */
    public long querySettlableAmountFen(String merchantNo) {
        Map<String, String> params = new HashMap<>();
        params.put("parentMerchantNo", properties.getMerchantNo());
        params.put("merchantNo", merchantNo);
        params.put("operatePeriod", "ALL");
        try {
            YopResponse response = apiClient.get(PATH_BALANCE, params);
            JsonNode root = parse(response);
            String amount = text(root, "settlableAmount");
            if (amount == null) {
                return 0L;
            }
            // 易宝返回元（两位小数），转为分
            return new BigDecimal(amount).movePointRight(2).longValueExact();
        } catch (Exception e) {
            log.warn("查询易宝待结算金额失败 merchantNo={} err={}", merchantNo, e.getMessage());
            return 0L;
        }
    }

    private JsonNode parse(YopResponse response) throws Exception {
        Object result = response.getResult();
        if (result == null) {
            return objectMapper.createObjectNode();
        }
        if (result instanceof String text) {
            return objectMapper.readTree(text);
        }
        return objectMapper.valueToTree(result);
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    static Long yuanToFen(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        return new BigDecimal(value.asText()).movePointRight(2).longValueExact();
    }

    private boolean allDetailsSettled(JsonNode details, long realAmount) {
        if (!details.isArray() || details.isEmpty()) return false;
        long total = 0;
        for (JsonNode detail : details) {
            String status = text(detail, "status");
            if (!("REMIT_SUCCESS".equals(status) || "SUCCESS".equals(status))
                    || !detail.path("correct").isBoolean() || detail.path("correct").asBoolean()) return false;
            String accountType = text(detail, "accountType");
            if (!java.util.Set.of("DEBIT_CARD", "PUBLIC_CARD", "PASSBOOK", "UNIT_SETTLE_CARD", "BANKACCOUNT")
                    .contains(accountType == null ? "" : accountType)) return false;
            Long paid = yuanToFen(detail, "realAmount");
            if (paid == null || paid <= 0) return false;
            total = Math.addExact(total, paid);
        }
        return total == realAmount;
    }

    private boolean allDetailsFailed(JsonNode details) {
        if (!details.isArray() || details.isEmpty()) return false;
        for (JsonNode detail : details) {
            String status = text(detail, "status");
            if (!("REMIT_FAIL".equals(status) || "ACCOUNTING_FAIL".equals(status))) return false;
        }
        return true;
    }

    /** 结算结果。 */
    public record SettleResult(boolean accepted, String yeepayFlowNo, String status, String failReason) {
    }

    /** 结算查询结果。 */
    public record SettleQueryResult(String status, String message, Long amountFen, Long actualReceivedFen, Long feeFen, String providerSettlementNo) {
        public SettleQueryResult(String status, String message, Long amountFen) { this(status,message,amountFen,null,null,null); }
    }
}
