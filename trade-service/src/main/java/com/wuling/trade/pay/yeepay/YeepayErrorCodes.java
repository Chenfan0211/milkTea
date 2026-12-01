package com.wuling.trade.pay.yeepay;

/**
 * 易宝错误码与状态常量。
 *
 * <p><b>为什么集中管理</b>：易宝的错误码此前散落在
 * {@code YeepayPaymentGateway#createOrder} / {@code prepayWithToken} /
 * {@code refund} / {@code isCollectFailure} 四处内联字符串比较里，
 * 增删一种错误类型要同时改多处，且没有一处能回答「哪些码算成功」。
 *
 * <p><b>错误码语义</b>（来自易宝开放平台文档）：
 * <ul>
 *   <li>{@code OPR00000} 业务成功</li>
 *   <li>{@code 00000} 部分接口（如 aggpay/pre-pay）返回的成功码</li>
 *   <li>{@code OPR21033} 归集金额超限</li>
 *   <li>{@code OPR26020} 账户余额不足</li>
 * </ul>
 *
 * <p><b>注意</b>：本类只承载「本项目实际处理到的码」。
 * 未列出的码一律按普通失败处理（记录日志并返回失败），
 * 不要在业务代码里对未知码做「猜测式」分支。
 */
public final class YeepayErrorCodes {

    private YeepayErrorCodes() {
    }

    // ---------------- 成功码 ----------------

    /** 易宝标准业务成功码。 */
    public static final String SUCCESS = "OPR00000";

    /** aggpay/pre-pay 等接口返回的成功码（与 OPR00000 等价）。 */
    public static final String SUCCESS_ALT = "00000";

    // ---------------- 归集类失败码 ----------------

    /** 归集金额超限：已分账部分不足或超出可归集额度。 */
    public static final String COLLECT_AMOUNT_EXCEED = "OPR21033";

    /** 账户余额不足：待分账账户余额不足以完成归集。 */
    public static final String INSUFFICIENT_BALANCE = "OPR26020";

    // ---------------- 退款状态 ----------------

    /** 退款成功。 */
    public static final String REFUND_STATUS_SUCCESS = "SUCCESS";

    /** 退款失败（易宝终态）。 */
    public static final String REFUND_STATUS_FAILED = "FAILED";

    /** 退款异常（易宝终态，通常需人工介入）。 */
    public static final String REFUND_STATUS_ABNORMAL = "ABNORMAL";

    /** 退款关闭（易宝终态）。 */
    public static final String REFUND_STATUS_CLOSED = "CLOSED";

    // ---------------- 支付状态 ----------------

    /** 支付成功。 */
    public static final String PAY_STATUS_SUCCESS = "SUCCESS";

    /**
     * 判断是否为成功码。
     *
     * <p>同时接受 {@link #SUCCESS} 与 {@link #SUCCESS_ALT}：
     * 易宝不同接口的成功码不统一，调用方不必各自写两遍判断。
     */
    public static boolean isSuccess(String code) {
        return SUCCESS.equals(code) || SUCCESS_ALT.equals(code);
    }

    /**
     * 是否为「归集不足」类错误。
     *
     * <p>命中时上层应改用 {@code refundAccountType=FUND_ACCOUNT}
     * （平台账户垫付）重试，并记对账异常向经营者追偿。
     *
     * <p>除错误码外还做文案兜底：易宝部分场景返回的码不在文档列表里，
     * 但描述文案稳定包含「归集」「余额不足」「分账退回金额超限」等词。
     */
    public static boolean isCollectFailure(String code, String message) {
        if (COLLECT_AMOUNT_EXCEED.equals(code) || INSUFFICIENT_BALANCE.equals(code)) {
            return true;
        }
        if (message == null) {
            return false;
        }
        return message.contains("归集")
                || message.contains("余额不足")
                || message.contains("分账退回金额超限");
    }

    /** 退款状态是否为失败终态（FAILED / ABNORMAL / CLOSED）。 */
    public static boolean isRefundFinalFailure(String status) {
        return REFUND_STATUS_FAILED.equalsIgnoreCase(status)
                || REFUND_STATUS_ABNORMAL.equalsIgnoreCase(status)
                || REFUND_STATUS_CLOSED.equalsIgnoreCase(status);
    }
}
