package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import com.wuling.trade.pay.wxpay.WxPayParams;
import com.wuling.trade.pay.wxpay.WxPayPrepayResult;
import com.wuling.trade.service.PaymentGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 易宝收款通道（微信小程序支付）。
 *
 * <p><b>两步下单，无法省略</b>：易宝官方《小程序支付》指引明确
 * 「小程序支付对接聚合统一下单接口」，且「小程序内只能使用小程序支付」。
 *
 * <ol>
 *   <li>{@code trade/order} —— 建单，传 {@code fundProcessType=DELAY_SETTLE}
 *       让钱进「待分账账户」（这样才能后续分账给经营者）；返回 token</li>
 *   <li>{@code aggpay/pre-pay} —— 用 token 换小程序唤起参数；
 *       {@code payWay=MINI_PROGRAM} + {@code userIp}（必填）</li>
 * </ol>
 *
 * <p><b>与微信的关键差异</b>：微信直接返回 prepay_id + 二次签名参数；
 * 易宝第二步返回的也是小程序唤起参数，字段名一致（appId/timeStamp/
 * nonceStr/package/signType/paySign），故前端可复用同一套
 * {@code wx.requestPayment} 调用。
 *
 * <p><b>条件装配</b>：仅 {@code app.pay.yeepay.channel=yeepay} 时创建。
 * 未启用时本类不存在，微信链路完全不受影响。
 */
@Component
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class YeepayPaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(YeepayPaymentGateway.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String PATH_ORDER = "/rest/v1.0/trade/order";
    private static final String PATH_PREPAY = "/rest/v1.0/aggpay/pre-pay";
    private static final String PATH_REFUND = "/rest/v1.0/trade/refund";

    private final YeepayApiClient apiClient;
    private final YeepayProperties properties;
    private final ObjectMapper objectMapper;
    private final String appId;

    public YeepayPaymentGateway(YeepayApiClient apiClient,
                                YeepayProperties properties,
                                ObjectMapper objectMapper,
                                @Value("${app.wx.app-id:}") String wxAppId) {
        this.apiClient = apiClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
        // 优先用易宝专用 mini-app-id；未配置时回落到 app.wx.app-id（同一个小程序）。
        // 独立配置的原因见 YeepayProperties#miniAppId 的注释。
        this.appId = resolveAppId(properties.getMiniAppId(), wxAppId);
    }

    /**
     * 解析实际使用的小程序 AppID。
     *
     * <p>易宝专用配置优先，其次回落登录用小程序 —— 两者通常是同一个小程序，
     * 但分开配置便于将来对接商户自有小程序时不出错。
     */
    private static String resolveAppId(String yeepayMiniAppId, String wxAppId) {
        if (yeepayMiniAppId != null && !yeepayMiniAppId.isBlank()) {
            return yeepayMiniAppId.trim();
        }
        return wxAppId;
    }

    @Override
    public String channel() {
        return "YEEPAY";
    }

    @Override
    public String fundMerchantNo() { return properties.getPlatformMerchantNo(); }

    /** 查询/关闭使用原收款商户及交易下单请求号。 */
    @Override
    public PaymentQueryResult queryOrder(String orderNo) {
        try {
            JsonNode root = parse(apiClient.get("/rest/v1.0/trade/order/query", orderIdentity(orderNo)));
            if (!YeepayErrorCodes.isSuccess(text(root,"code")) || !orderNo.equals(text(root,"orderId"))
                    || !properties.getPlatformMerchantNo().equals(text(root,"merchantNo"))) return null;
            String status=text(root,"status");
            if (status==null) return null;
            if ("CLOSE".equalsIgnoreCase(status)) status="CLOSED";
            String money=text(root,"orderAmount");
            Long cents=money==null?null:new java.math.BigDecimal(money).movePointRight(2).longValueExact();
            String currency=text(root,"currencyCode");
            return new PaymentQueryResult(status,text(root,"message"),text(root,"uniqueOrderNo"),cents,
                    orderNo,currency==null||currency.isBlank()?"CNY":currency,text(root,"merchantNo"),
                    text(root.path("payerInfo"),"appID"),text(root.path("payerInfo"),"userID"));
        } catch (Exception e) {
            log.warn("易宝交易查单未确认 orderNo={}",orderNo,e);
            return null;
        }
    }

    /**
     * 储值本金归集前核对原延迟清算订单。
     * 易宝服务商查询订单协议含 clearStatus、unSplitAmount、ypSettleAmount。
     * 支付成功本身不足以释放储值本金；未清算、已退款或存在其他分账均待核查。
     */
    public Long queryStoredValueClearing(String orderNo, String transactionId, String merchantNo, long amount) {
        if (orderNo == null || !orderNo.startsWith("CZ") || transactionId == null || transactionId.isBlank()
                || merchantNo == null || !merchantNo.equals(properties.getPlatformMerchantNo()) || amount <= 0) return null;
        try {
            JsonNode root = parse(apiClient.get("/rest/v1.0/trade/order/query", orderIdentity(orderNo)));
            if (!YeepayErrorCodes.isSuccess(text(root,"code")) || !orderNo.equals(text(root,"orderId"))
                    || !merchantNo.equals(text(root,"merchantNo")) || !transactionId.equals(text(root,"uniqueOrderNo"))
                    || !"SUCCESS".equals(text(root,"status")) || !"SUCCESS".equals(text(root,"clearStatus"))
                    || !"DELAY_SETTLE".equals(text(root,"fundProcessType")) || !Long.valueOf(amount).equals(queryFen(root,"orderAmount"))) return null;
            String currency = text(root,"currencyCode"), parent = text(root,"parentMerchantNo");
            if ((currency != null && !currency.isBlank() && !"CNY".equals(currency))
                    || (parent != null && !properties.getMerchantNo().equals(parent))) return null;
            Long refunded = queryFen(root,"totalRefundAmount"), divided = queryFen(root,"totalDivideAmount");
            if ((refunded != null && refunded != 0) || (divided != null && divided != 0)) return null;
            Long settled = queryFen(root,"ypSettleAmount"), available = queryFen(root,"unSplitAmount");
            if (settled == null || available == null || settled <= 0 || !settled.equals(available)) return null;
            // 渠道可能扣除手续费后实际本金小于充值面额；只归集已核实剩余资金。
            return Math.min(amount, available);
        } catch (Exception e) {
            log.warn("储值充值清算查单待核实 orderNo={}", orderNo);
            return null;
        }
    }

    /** 直接订单清算必须以原延迟清算支付的真实查单为证，允许此前已发生的部分分账。 */
    public Long queryDirectOrderClearing(String orderNo,String transactionId,String merchantNo,long amount) {
        if (orderNo==null || orderNo.isBlank() || orderNo.startsWith("CZ") || com.wuling.trade.pay.promotion.PromotionPaymentService.isOrder(orderNo)
                || transactionId==null || transactionId.isBlank() || merchantNo==null || merchantNo.isBlank() || amount<=0L) return null;
        try {
            Map<String,String> params=orderIdentity(orderNo);
            params.put("merchantNo",merchantNo);
            JsonNode root=parse(apiClient.get("/rest/v1.0/trade/order/query",params));
            if (!YeepayErrorCodes.isSuccess(text(root,"code")) || !orderNo.equals(text(root,"orderId"))
                    || !merchantNo.equals(text(root,"merchantNo")) || !transactionId.equals(text(root,"uniqueOrderNo"))
                    || !"SUCCESS".equals(text(root,"status")) || !"SUCCESS".equals(text(root,"clearStatus"))
                    || !"DELAY_SETTLE".equals(text(root,"fundProcessType")) || !Long.valueOf(amount).equals(queryFen(root,"orderAmount"))) return null;
            String currency=text(root,"currencyCode"),parent=text(root,"parentMerchantNo");
            if (currency!=null && !currency.isBlank() && !"CNY".equals(currency)
                    || parent!=null && !properties.getMerchantNo().equals(parent)) return null;
            Long settled=queryFen(root,"ypSettleAmount"),available=queryFen(root,"unSplitAmount");
            if (settled==null || available==null || settled<0 || available<0 || settled>amount || available>settled) return null;
            return available;
        } catch (Exception e) {
            log.warn("直付订单清算查单待核实 orderNo={}",orderNo);
            return null;
        }
    }

    private Long queryFen(JsonNode root, String field) {
        String value = text(root, field);
        return value == null ? null : new java.math.BigDecimal(value).movePointRight(2).longValueExact();
    }

    @Override
    public boolean closeOrder(String orderNo) {
        try {
            JsonNode root=parse(apiClient.post("/rest/v1.0/trade/order/close",orderIdentity(orderNo)));
            if (!YeepayErrorCodes.isSuccess(text(root,"code")) || !orderNo.equals(text(root,"orderId"))) return false;
            PaymentQueryResult query=queryOrder(orderNo);
            return query!=null && "CLOSED".equalsIgnoreCase(query.tradeState());
        } catch(Exception e) {
            log.warn("易宝订单关闭未确认 orderNo={}",orderNo,e);
            return false;
        }
    }

    private Map<String,String> orderIdentity(String orderNo) {
        Map<String,String> params=new HashMap<>();
        params.put("parentMerchantNo",properties.getMerchantNo());
        params.put("merchantNo",properties.getPlatformMerchantNo());
        params.put("orderId",orderNo);
        return params;
    }

    /** 旧接口：仅返回 token，保留兼容（真实支付走 prepayForMiniApp）。 */
    @Override
    public String prepay(String orderNo, long amount) {
        try {
            String token = createOrder(orderNo, amount, null);
            return token == null ? null : "YEEPAY-" + token;
        } catch (Exception e) {
            log.error("易宝下单失败 orderNo={} err={}", orderNo, e.getMessage());
            return null;
        }
    }

    @Override
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description) {
        return prepayForMiniApp(orderNo, amountFen, payerOpenid, description, null, null);
    }

    @Override
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description,
                                              LocalDateTime expireTime) {
        return prepayForMiniApp(orderNo, amountFen, payerOpenid, description, expireTime, null);
    }

    /**
     * 小程序下单（两步）。
     *
     * @param clientIp 用户真实 IP，{@code aggpay/pre-pay} 必填；
     *                 由调用方从请求头解析后传入
     */
    public WxPayPrepayResult prepayForMiniApp(String orderNo, long amountFen,
                                              String payerOpenid, String description,
                                              LocalDateTime expireTime, String clientIp) {
        if (appId == null || appId.isBlank()) {
            log.error("易宝小程序支付缺少 appId 配置（app.wx.app-id）");
            return null;
        }
        if (payerOpenid == null || payerOpenid.isBlank()) {
            log.error("易宝小程序支付缺少 openid orderNo={}", orderNo);
            return null;
        }
        // userIp 是 aggpay/pre-pay 的必填项，缺失时下单必失败
        String userIp = clientIp == null || clientIp.isBlank() ? "127.0.0.1" : clientIp;

        try {
            // 步骤一：建单，标记延迟分账
            String token = createOrder(orderNo, amountFen, expireTime);
            if (token == null) {
                return null;
            }
            // 步骤二：用 token 换唤起参数
            return prepayWithToken(orderNo, token, payerOpenid, description, userIp);
        } catch (Exception e) {
            log.error("易宝小程序下单异常 orderNo={} err={}", orderNo, e.getMessage());
            return null;
        }
    }

    /**
     * 步骤一：{@code trade/order} 建单。
     *
     * <p>关键参数 {@code fundProcessType=DELAY_SETTLE}：
     * 钱进「待分账账户」而非平台资金账户，这是后续分账给经营者的前提。
     */
    private String createOrder(String orderNo, long amountFen, LocalDateTime expireTime) {
        Map<String, String> params = new HashMap<>();
        params.put("parentMerchantNo", properties.getMerchantNo());
        params.put("merchantNo", properties.getPlatformMerchantNo());
        params.put("orderId", orderNo);
        params.put("orderAmount", fenToYuan(amountFen));
        params.put("goodsName", "五零时光");
        // 等级开通费和礼品卡资金统一归平台，使用实时结算。
        boolean platformPurchase=com.wuling.trade.pay.promotion.PromotionPaymentService.isOrder(orderNo)
                || com.wuling.trade.service.PaymentService.isGiftCardOrder(orderNo);
        params.put("fundProcessType", platformPurchase?"REAL_TIME":"DELAY_SETTLE");
        params.put("notifyUrl", properties.notifyUrl("/api/v1/app/yeepay/notify/pay"));
        // 清算回调：清算成功后才能分账/退款
        if(!platformPurchase) params.put("csUrl", properties.notifyUrl("/api/v1/app/yeepay/notify/clearing"));
        if (expireTime != null) {
            params.put("expiredTime", expireTime.format(FMT));
        }
        YopResponse response = apiClient.post(PATH_ORDER, params);
        JsonNode root = parse(response);
        String code = text(root, "code");
        if (!YeepayErrorCodes.isSuccess(code)) {
            log.warn("易宝建单失败 orderNo={} code={} msg={}",
                    orderNo, code, text(root, "message"));
            return null;
        }
        String token = text(root, "token");
        if (token == null || token.isBlank()) {
            log.error("易宝建单未返回 token orderNo={}", orderNo);
            return null;
        }
        log.info("易宝建单成功 orderNo={} uniqueOrderNo={}", orderNo, text(root, "uniqueOrderNo"));
        return token;
    }

    /** 步骤二：{@code aggpay/pre-pay} 用 token 换小程序唤起参数。 */
    private WxPayPrepayResult prepayWithToken(String orderNo, String token,
                                              String openid, String description, String userIp) {
        Map<String, String> params = new HashMap<>();
        // 传了 token 可省略 merchantNo / orderId / orderAmount
        params.put("token", token);
        params.put("payWay", "MINI_PROGRAM");
        params.put("channel", "WECHAT");
        params.put("scene", "ONLINE");
        params.put("appId", appId);
        params.put("userId", openid);
        params.put("userIp", userIp);
        params.put("goodsName", description == null ? "五零时光" : description);

        YopResponse response = apiClient.post(PATH_PREPAY, params);
        JsonNode root = parse(response);
        String code = text(root, "code");
        if (!YeepayErrorCodes.isSuccess(code)) {
            log.warn("易宝预下单失败 orderNo={} code={} msg={}",
                    orderNo, code, text(root, "message"));
            return null;
        }

        // 易宝不同接口的字段大小写不统一（appId / appid、paySign / sign），
        // 这里全部做多候选匹配，避免联调时因大小写差异白跑一轮。
        // 若易宝实际返回的字段名与候选都不符，会在下方日志中暴露，便于对齐。
        WxPayParams payParams = new WxPayParams();
        payParams.setAppId(firstText(root, "appId", "appid", "app_id"));
        payParams.setTimeStamp(firstText(root, "timeStamp", "timestamp", "time_stamp"));
        payParams.setNonceStr(firstText(root, "nonceStr", "noncestr", "nonce_str"));
        payParams.setPackageValue(firstText(root, "package", "packageValue", "prepayPackage"));
        payParams.setSignType(firstText(root, "signType", "signtype", "sign_type"));
        payParams.setPaySign(firstText(root, "paySign", "pay_sign", "sign"));

        // 关键字段缺失时记录完整响应（脱敏后），供联调时精确对齐字段名。
        // 不在这里抛异常：让上层按「通道不支持小程序支付」处理，
        // 用户看到的是友好提示，运维从日志里拿到排查依据。
        if (payParams.getPaySign() == null || payParams.getPackageValue() == null
                || payParams.getTimeStamp() == null) {
            log.error("易宝预下单响应缺少小程序唤起参数 orderNo={} 响应={} "
                            + "（需要 timeStamp/nonceStr/package/signType/paySign）",
                    orderNo, root.toString());
        }

        WxPayPrepayResult result = new WxPayPrepayResult();
        result.setPrepayId(text(root, "prepayId"));
        result.setParams(payParams);
        return result;
    }

    /**
     * 退款（带归集明细）。
     *
     * <p>{@code divideBackDetail} 由 server 侧按分账进度构造：
     * 已分账的传明细分账单号归集，未分账的从待分账账户扣。
     * 该参数为 null 时表示整单未分账，直接从待分账账户退。
     */
    @Override
    public RefundApplyResult refund(String orderNo, String refundNo, long refundAmountFen,
                                    long originalTotalFen, String reason,
                                    List<Map<String, Object>> divideBackDetail) {
        Map<String, String> params = new HashMap<>();
        params.put("parentMerchantNo", properties.getMerchantNo());
        params.put("merchantNo", properties.getPlatformMerchantNo());
        params.put("orderId", orderNo);
        params.put("refundRequestId", refundNo);
        params.put("refundAmount", fenToYuan(refundAmountFen));
        if (reason != null && !reason.isBlank()) {
            params.put("description", reason);
        }
        params.put("notifyUrl", properties.notifyUrl("/api/v1/app/yeepay/notify/refund"));
        if (divideBackDetail != null && !divideBackDetail.isEmpty()) {
            params.put("divideBackDetail", toJson(divideBackDetail));
        }
        try {
            YopResponse response = apiClient.post(PATH_REFUND, params);
            JsonNode root = parse(response);
            String code = text(root, "code");
            String status = text(root, "status");
            if (!YeepayErrorCodes.isSuccess(code)) {
                String message = text(root, "message");
                log.warn("易宝退款未受理 orderNo={} refundNo={} code={} msg={}",
                        orderNo, refundNo, code, message);
                // 归集不足类错误：分出去的钱收不回来，需平台垫付并记对账异常
                boolean collectFailed = YeepayErrorCodes.isCollectFailure(code, message);
                // 注意参数语义：第 4 个是 unknown，第 5 个才是 collectFailed。
                // 归集失败是【明确失败】，绝不能标成 unknown ——
                // 标成 unknown 会让调用方保留「退款中」等待查单，
                // 而实际该单已确定失败，永远等不到结果，且垫付不入对账池。
                return new RefundApplyResult(false, null,
                        message == null ? "退款失败（" + code + "）" : message,
                        false, collectFailed);
            }
            return new RefundApplyResult(true, text(root, "uniqueRefundNo"), null, false, false);
        } catch (Exception e) {
            log.error("易宝退款调用异常 orderNo={} refundNo={} err={}",
                    orderNo, refundNo, e.getMessage());
            // unknown=true：请求可能已到达易宝，不能直接判失败
            return new RefundApplyResult(false, null, "退款请求异常：" + e.getMessage(), true, false);
        }
    }

    @Override
    public String queryRefund(String orderNo, String refundNo) {
        return queryRefundStatus(orderNo,refundNo,null);
    }

    @Override
    public String queryRefundVerifiedAmount(String orderNo,String refundNo,long expectedAmount) {
        return queryRefundStatus(orderNo,refundNo,expectedAmount);
    }

    @Override
    public String queryRefundVerifiedAmounts(String orderNo,String refundNo,long expectedAmount,long originalAmount) {
        // 易宝退款查询可核对原商户、原交易订单、退款请求及退款金额。
        if(expectedAmount<=0 || originalAmount<expectedAmount)return null;
        return queryRefundStatus(orderNo,refundNo,expectedAmount);
    }

    private String queryRefundStatus(String orderNo,String refundNo,Long expectedAmount) {
        Map<String, String> params = new HashMap<>();
        params.put("parentMerchantNo", properties.getMerchantNo());
        params.put("merchantNo", properties.getPlatformMerchantNo());
        params.put("orderId", orderNo);
        params.put("refundRequestId", refundNo);
        try {
            YopResponse response = apiClient.get("/rest/v1.0/trade/refund/query", params);
            JsonNode root = parse(response);
            if (!YeepayErrorCodes.isSuccess(text(root,"code")) || !orderNo.equals(text(root,"orderId"))
                    || !refundNo.equals(text(root,"refundRequestId"))) return null;
            if(expectedAmount!=null && (!properties.getPlatformMerchantNo().equals(text(root,"merchantNo"))
                    || text(root,"refundAmount")==null || new java.math.BigDecimal(text(root,"refundAmount")).movePointRight(2).longValueExact()!=expectedAmount)) return null;
            return text(root, "status");
        } catch (Exception e) {
            log.warn("查询易宝退款失败 orderNo={} refundNo={} err={}",
                    orderNo, refundNo, e.getMessage());
            return null;
        }
    }

    /**
     * 易宝回调不走「共享密钥 + HMAC 签名」这套机制，因此本方法不适用。
     *
     * <p><b>为什么显式抛异常而不是 return false</b>：
     * 易宝回调的保护手段是「数字信封解密」（RSA 加密随机密钥 + AES 加密业务数据
     * + SHA256 签名），实现在 {@link YeepayNotifyService#decrypt}，
     * 由 {@link YeepayNotifyController} 直接调用，不经过本方法。
     *
     * <p>若这里返回 false，未来有人按微信模式（先 verifyCallback 再解析）
     * 调用本方法时，会得到一个「验签失败」的结论却查不到原因；
     * 抛异常能立即暴露「调错了方法」这一事实。
     */
    @Override
    public boolean verifyCallback(String payload, String signature) {
        throw new UnsupportedOperationException(
                "易宝回调使用数字信封解密（见 YeepayNotifyService#decrypt），"
                        + "不走共享密钥签名校验，不应调用 verifyCallback");
    }

    // ---------------- 工具 ----------------

    private String fenToYuan(long fen) {
        return String.format("%.2f", fen / 100.0);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("易宝报文序列化失败", e);
        }
    }

    private JsonNode parse(YopResponse response) {
        Object result = response.getResult();
        if (result == null) {
            return objectMapper.createObjectNode();
        }
        try {
            if (result instanceof String text) {
                return objectMapper.readTree(text);
            }
            return objectMapper.valueToTree(result);
        } catch (Exception e) {
            log.warn("解析易宝响应失败 err={}", e.getMessage());
            return objectMapper.createObjectNode();
        }
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    /** 字段名在不同易宝接口上有大小写差异，取首个非空。 */
    private String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
