package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 服务商交易产品的余额分账，发起平台资金账户到已入驻商户账户的独立资金划转。 */
@Service
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class YeepayBalanceDivideService {
    private static final String APPLY = "/rest/v1.0/divide/balance/apply";
    private static final String QUERY = "/rest/v1.0/divide/balance/query";
    private static final String RETURN = "/rest/v1.0/divide/back/apply";
    private static final String RETURN_QUERY = "/rest/v1.0/divide/balance/back-query";
    private static final String ACCOUNT = "YEEPAY_ACCOUNT";
    private static final String RECEIVER_TYPE = "MERCHANT";
    private final YeepayApiClient api;
    private final YeepayProperties properties;
    private final ObjectMapper json;
    private final boolean newTransfersEnabled;
    private long maxFeeFen=-1L;

    public YeepayBalanceDivideService(YeepayApiClient api, YeepayProperties properties, ObjectMapper json,
                                     @Value("${app.pay.yeepay.balance-divide-enabled:false}") boolean newTransfersEnabled) {
        this.api = api;
        this.properties = properties;
        this.json = json;
        this.newTransfersEnabled = newTransfersEnabled;
    }

    @Value("${app.yeepay.balance-divide-max-fee-fen:-1}")
    void setBalanceDivideMaxFeeFen(long maxFeeFen) { this.maxFeeFen=maxFeeFen; }

    public boolean available() { return newTransfersEnabled && maxFeeFen>=0L && present(properties.getPlatformMerchantNo()); }

    public Result apply(Request request) {
        if (!valid(request)) return Result.unavailable("余额分账请求缺少商编、金额或原交易明细");
        try {
            if (request.isReturn()) {
                String detail = json.writeValueAsString(List.of(Map.of("detailNo", request.originalDetailNo(),
                        "amount", yuan(request.amountFen()), "divideBackReason", "原路资金退回")));
                String body = json.writeValueAsString(Map.of("merchantNo", request.merchantNo(),
                        "divideBackRequestId", request.requestNo(), "divideRequestId", request.originalRequestNo(),
                        "divideBackDetail", detail));
                return verify(request, api.postJson(RETURN, body), false);
            }
            if (!available() || !request.merchantNo().equals(properties.getPlatformMerchantNo())) {
                return Result.unavailable("易宝余额分账产品或外扣费用上限尚未启用，或平台商编已变更");
            }
            // 按服务商/平台商余额分账产品规范：平台商出资时 parentMerchantNo 为平台商本身。
            String detail = json.writeValueAsString(List.of(Map.of("ledgerNo", request.receiverNo(), "ledgerType", RECEIVER_TYPE,
                    "divideAmount", yuan(request.amountFen()), "feeChargeSide", "OUTSIDE", "divideReason", "商城资金清算")));
            return verify(request, api.post(APPLY, Map.of("parentMerchantNo", request.parentMerchantNo(),
                    "merchantNo", request.merchantNo(), "divideRequestId", request.requestNo(), "accountType", ACCOUNT,
                    "divideDetail", detail)), false);
        } catch (Exception e) { return Result.processing("易宝余额分账提交结果未知"); }
    }

    /** 查询只使用原始提交参数；停用新划转后仍可查询和归还历史已确认资金。 */
    public Result query(Request request) {
        if (!valid(request)) return Result.processing("余额分账原请求不完整，等待核查");
        try {
            YopResponse response;
            if (request.isReturn()) {
                String body = json.writeValueAsString(Map.of("merchantNo", request.merchantNo(), "divideBackRequestId", request.requestNo()));
                response = api.postJson(RETURN_QUERY, body);
            } else {
                response = api.get(QUERY, Map.of("merchantNo", request.merchantNo(), "divideRequestId", request.requestNo()));
            }
            return verify(request, response, true);
        } catch (Exception e) { return Result.processing("易宝余额分账查询结果未知"); }
    }

    private Result verify(Request request, YopResponse response, boolean query) throws Exception {
        if (response == null || response.getResult() == null) return Result.processing("易宝余额分账无响应");
        Object result = response.getResult();
        JsonNode root = result instanceof String text ? json.readTree(text) : json.valueToTree(result);
        // SR000000 表示接口调用成功，不能直接作为资金成功依据。
        if (query && "SR000006".equals(text(root, "code"))) return new Result("NOT_FOUND", null, null, "易宝未查到该资金请求");
        if (!"SR000000".equals(text(root, "code"))) return Result.processing("易宝余额分账业务结果待核对");
        JsonNode data = root.path("data");
        String accountType = text(data, "accountType");
        if (!request.merchantNo().equals(text(data, "merchantNo")) || (present(accountType) && !ACCOUNT.equals(accountType))) {
            return Result.processing("易宝响应出资商户或账户类型不一致");
        }
        if (request.isReturn()) {
            if (!request.requestNo().equals(text(data, "divideBackRequestId"))
                    || !request.originalRequestNo().equals(text(data, "divideRequestId"))) return Result.processing("易宝退回请求号不一致");
        } else if (!request.requestNo().equals(text(data, "divideRequestId"))
                || !request.parentMerchantNo().equals(text(data, "parentMerchantNo"))) return Result.processing("易宝分账请求号或平台商编不一致");

        JsonNode raw = data.path(request.isReturn() ? "divideBackDetail" : "divideDetail");
        JsonNode details = raw.isTextual() ? json.readTree(raw.asText()) : raw;
        // 本系统一次提交一个子商户，整个响应必须与这一笔相符。
        if (!details.isArray() || details.size() != 1) return Result.processing("易宝资金明细未唯一匹配");
        JsonNode detail = details.get(0);
        if (!request.receiverNo().equals(text(detail, "receiverNo")) || !amountMatches(detail,
                request.isReturn() ? "amount" : "divideAmount", request.amountFen())) {
            return Result.processing("易宝资金明细接收方或金额不一致");
        }
        if (request.isReturn() && !request.originalDetailNo().equals(text(detail, "detailNo")))
            return Result.processing("易宝归还原分账明细不一致");
        if (!request.isReturn() && !RECEIVER_TYPE.equals(text(detail, "receiverType")))
            return Result.processing("易宝资金接收账户类型不一致");
        String debitAccountType = text(detail, "accountType");
        if (request.isReturn() && present(debitAccountType) && !ACCOUNT.equals(debitAccountType))
            return Result.processing("易宝退回扣账账户类型不一致");
        String status = text(data, "status"), detailStatus = text(detail, "status");
        // 文档的老版本响应只有明细状态；新版同时返回批次状态时还需一致。
        if ("FAIL".equals(detailStatus) && (!present(status) || "FAIL".equals(status))) {
            String failedDetail=text(detail,request.isReturn()?"detailBackNo":"detailNo");
            Long failedCredit=amount(detail,request.isReturn()?"returnReceiveAmount":"receiveAmount");
            Long failedDebit=amount(detail,request.isReturn()?"returnDebitAmount":"debitAmount");
            Long failedFee=amount(detail,request.isReturn()?"returnFeeAmount":"feeAmount");
            if (failedCredit!=null && failedCredit!=0 || failedDebit!=null && failedDebit<0 || failedFee!=null && failedFee<0) {
                return Result.processing("易宝失败状态与实际金额凭证不一致");
            }
            // 失败状态不代表一定没有费用。仅在有唯一渠道明细、实收为零且实际扣款与费用吻合时确认失败费。
            if (present(failedDetail) && failedDebit!=null && failedCredit!=null && (failedFee==null || failedFee.equals(failedDebit))) {
                return new Result("FAIL",failedDetail,failedDetail,"易宝余额分账已明确失败",failedDebit,0L,failedDebit);
            }
            if (failedDebit!=null && failedDebit>0) return Result.processing("易宝失败实扣费用尚缺完整凭证");
            return new Result("FAIL",failedDetail,failedDetail,"易宝余额分账已明确失败");
        }
        if (!"SUCCESS".equals(detailStatus) || (present(status) && !"SUCCESS".equals(status))) return Result.processing("易宝资金明细处理中");
        // 收款方必须足额入账。扣款及手续费作为实账证据保存，允许渠道按外扣方式另收手续费。
        Long credited = amount(detail, request.isReturn() ? "returnReceiveAmount" : "receiveAmount");
        Long debited = amount(detail, request.isReturn() ? "returnDebitAmount" : "debitAmount");
        Long fee = amount(detail, request.isReturn() ? "returnFeeAmount" : "feeAmount");
        // 两项明确的实际金额按外扣费用口径推导第三项，三项已存在则核对一致性。
        if (credited == null && debited != null && fee != null) credited = Math.subtractExact(debited, fee);
        else if (debited == null && credited != null && fee != null) debited = Math.addExact(credited, fee);
        else if (fee == null && debited != null && credited != null) fee = Math.subtractExact(debited, credited);
        boolean funded = credited != null && credited == request.amountFen()
                && (debited == null || debited >= credited)
                && (fee == null || fee >= 0)
                && (debited == null || fee == null || debited - credited == fee)
                && (!request.isReturn() || debited != null);
        String detailNo = text(detail, request.isReturn() ? "detailBackNo" : "detailNo");
        if (!funded || !present(detailNo)) return Result.processing("易宝资金实际入账金额或明细号待核对");
        // 余额分账响应没有独立的批次流水号，易宝唯一明细号作为可对账渠道凭据。
        return new Result("SUCCESS", detailNo, detailNo, null, debited, credited, fee);
    }

    private boolean valid(Request request) {
        return request != null && present(request.requestNo()) && present(request.merchantNo())
                && present(request.receiverNo()) && request.merchantNo().equals(request.parentMerchantNo())
                && request.amountFen() > 0 && (request.isReturn()
                ? present(request.originalDetailNo()) && !request.requestNo().equals(request.originalRequestNo())
                : !present(request.originalChannelNo()) && !present(request.originalDetailNo()));
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private boolean amountMatches(JsonNode node, String name, long fen) {
        Long value = amount(node, name);
        return value != null && value == fen;
    }

    private Long amount(JsonNode node, String name) {
        String value = text(node, name);
        return value == null ? null : new BigDecimal(value).movePointRight(2).longValueExact();
    }

    private static String yuan(long fen) { return BigDecimal.valueOf(fen, 2).toPlainString(); }
    private static boolean present(String s) { return s != null && !s.isBlank(); }

    public record Request(String requestNo, String parentMerchantNo, String merchantNo, String receiverNo,
                          long amountFen, String originalRequestNo, String originalChannelNo, String originalDetailNo) {
        boolean isReturn() { return present(originalRequestNo); }
    }

    public record Result(String status, String channelNo, String detailNo, String error, Long debitFen, Long creditFen, Long feeFen) {
        public Result(String status, String channelNo, String detailNo, String error) { this(status, channelNo, detailNo, error, null, null, null); }
        static Result unavailable(String reason) { return new Result("UNAVAILABLE", null, null, reason); }
        static Result processing(String reason) { return new Result("PROCESSING", null, null, reason); }
    }
}
