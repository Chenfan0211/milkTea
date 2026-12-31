package com.wuling.trade.pay.yeepay;

import com.yeepay.yop.sdk.model.YopRequestConfig;
import com.yeepay.yop.sdk.service.common.YopClient;
import com.yeepay.yop.sdk.service.common.request.YopRequest;
import com.yeepay.yop.sdk.service.common.response.YopResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 易宝 API 调用封装。
 *
 * <p><b>为什么不用业务 SDK</b>：业务 SDK（{@code yop-java-sdk-*} 的 service 包）
 * 会把所有易宝产品（发票 / 钱包 / 银联 …）的模型类都拉进来，体积大且与实际
 * 用到的面（入驻 / 分账 / 结算 / 提现）严重不匹配。基础 SDK + {@link YopRequest}
 * 拼参数的可控性更好，也便于在日志里精确控制敏感字段。
 *
 * <p><b>参数编码</b>：易宝要求「非 ASCII 与特殊字符做两次 URL 编码」。
 * SDK 内部会做一次，调用方需要保证传的是原始值而不是已编码值——
 * 因此本类<b>不做任何预编码</b>，避免双重编码导致中文乱码。
 *
 * <p><b>日志纪律</b>：只记录路径、请求号、返回码，
 * <b>绝不</b>记录完整报文（含证件号、银行卡号、金额明细）。
 */
@Component
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class YeepayApiClient {

    private static final Logger log = LoggerFactory.getLogger(YeepayApiClient.class);

    private final YopClient yopClient;
    private final YeepayProperties properties;

    /**
     * 是否跳过易宝响应验签。
     *
     * <p>配置项 {@code app.pay.yeepay.skip-verify-sign}，默认 false。
     * 详细取舍见 {@link #requestConfig()} 的注释。
     */
    private final boolean skipVerifySign;

    public YeepayApiClient(YopClient yopClient, YeepayProperties properties,
                           @org.springframework.beans.factory.annotation.Value(
                                   "${app.pay.yeepay.skip-verify-sign:false}") boolean skipVerifySign) {
        this.yopClient = yopClient;
        this.properties = properties;
        this.skipVerifySign = skipVerifySign;
        if (properties.getHttpTimeoutMs() <= 0) {
            throw new IllegalStateException("YEEPAY_HTTP_TIMEOUT_MS 必须大于 0");
        }
        if (skipVerifySign && !properties.isSandbox()) {
            throw new IllegalStateException("非沙箱易宝环境禁止关闭响应验签");
        }
        if (skipVerifySign) {
            log.warn("易宝响应验签已关闭（app.pay.yeepay.skip-verify-sign=true）。"
                    + "仅限测试联调使用，生产必须配置平台证书并关闭本开关。");
        }
    }

    /**
     * 发起 POST 请求。
     *
     * @param path   接口路径，如 {@code /rest/v2.0/mer/register/saas/merchant}
     * @param params 表单参数（原始值，不做预编码）
     * @return 响应对象
     */
    public YopResponse post(String path, Map<String, String> params) {
        YopRequest request = new YopRequest(path, "POST", requestConfig());
        if (params != null) {
            params.forEach(request::addParameter);
        }
        try {
            long start = System.currentTimeMillis();
            YopResponse response = yopClient.request(request);
            log.info("易宝调用 path={} requestNo={} cost={}ms",
                    path, params == null ? null : params.get("requestNo"),
                    System.currentTimeMillis() - start);
            return response;
        } catch (Exception e) {
            log.error("易宝调用失败 path={} requestNo={} err={} cause={}",
                    path, params == null ? null : params.get("requestNo"),
                    e.getMessage(), causeText(e));
            throw new YeepayApiException("易宝接口调用失败：" + e.getMessage(), e);
        }
    }

    /**
     * 发起 GET 请求（查询类接口）。
     */
    public YopResponse get(String path, Map<String, String> params) {
        YopRequest request = new YopRequest(path, "GET", requestConfig());
        if (params != null) {
            params.forEach(request::addParameter);
        }
        try {
            return yopClient.request(request);
        } catch (Exception e) {
            log.error("易宝查询失败 path={} err={} cause={}", path, e.getMessage(), causeText(e));
            throw new YeepayApiException("易宝接口查询失败：" + e.getMessage(), e);
        }
    }

    /** 余额分账退回接口采用 JSON 请求体，而非普通表单。 */
    public YopResponse postJson(String path, String content) {
        YopRequest request = new YopRequest(path, "POST", requestConfig());
        request.setContent(content);
        try {
            return yopClient.request(request);
        } catch (Exception e) {
            log.warn("易宝 JSON 接口调用结果未知 path={} err={}", path, e.getClass().getSimpleName());
            throw new YeepayApiException("易宝 JSON 接口调用失败", e);
        }
    }

    /**
     * 请求配置。
     *
     * <p><b>skipVerifySign 的作用与取舍</b>：开启后 SDK 不校验易宝响应的签名。
     *
     * <p>为什么需要这个开关：SDK 4.4.15 在 Java 17 + Jackson 2.17 下，
     * 验签前需要先下载「易宝平台 SM2 证书」，而下载接口的响应是 JSON 对象，
     * SDK 的 {@code KeepAsRawStringDeserializer} 期望字符串，
     * 反序列化直接抛 {@code IllegalArgumentException}，导致所有调用失败。
     * 在拿到平台证书之前，这是唯一能打通链路的办法。
     *
     * <p><b>安全影响</b>：跳过验签意味着无法确认响应确实来自易宝，
     * 理论上存在中间人篡改风险。因此：
     * <ul>
     *   <li>仅在测试/联调阶段开启（{@code app.pay.yeepay.skip-verify-sign=true}）；</li>
     *   <li>生产环境必须关闭，并把平台证书放到 SDK 的证书目录；</li>
     *   <li>回调验签（{@code YeepayNotifyService#decrypt}）走的是数字信封解密，
     *       不经过本开关，始终受保护。</li>
     * </ul>
     */
    private YopRequestConfig requestConfig() {
        // 每次新建：SDK 可能复用配置对象，共享实例会被并发修改
        YopRequestConfig config = new YopRequestConfig();
        config.setServerRoot(properties.serverRoot());
        config.setConnectTimeout(properties.getHttpTimeoutMs());
        config.setReadTimeout(properties.getHttpTimeoutMs());
        config.setSkipVerifySign(skipVerifySign);
        if (skipVerifySign) {
            // 必须同时关闭加密 —— 这是关键：
            // SDK 的 Sm2Enhancer（请求加密）在加载「平台 SM2 证书」时，
            // 走的是与验签相同的证书下载链路，同样会触发
            // KeepAsRawStringDeserializer 反序列化崩溃。
            // 只关验签不关加密，证书下载仍会发生。
            config.setNeedEncrypt(false);
            config.setTotalEncrypt(false);
        }
        return config;
    }

    /**
     * 外层经常只是 SDK 的 {@code UnExpected Error,}，真正的原因在 cause 链上。
     * 最多展开 4 层，避免日志被循环引用撑满。
     */
    private static String causeText(Throwable error) {
        Throwable cause = error.getCause();
        if (cause == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        int depth = 0;
        while (cause != null && depth < 4) {
            if (depth > 0) {
                text.append(" <- ");
            }
            text.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage());
            cause = cause.getCause();
            depth++;
        }
        return text.toString();
    }

    /** 易宝调用异常（网络或 SDK 层）。 */
    public static class YeepayApiException extends RuntimeException {
        public YeepayApiException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
