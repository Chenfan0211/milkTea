package com.wuling.trade.pay.yeepay;

import com.wuling.trade.service.PaymentGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PaymentGateway.RefundApplyResult} 的语义回归测试。
 *
 * <p><b>为什么必须锁死这个语义</b>：这个 record 有 5 个布尔位，
 * 其中 {@code unknown} 与 {@code collectFailed} 长得很像但含义完全相反：
 * <ul>
 *   <li>{@code unknown=true}：请求可能已到达三方，必须保留「退款中」等查单</li>
 *   <li>{@code collectFailed=true}：明确失败，平台需垫付并记对账异常</li>
 * </ul>
 *
 * <p>2026-11-30 曾出现真实缺陷：易宝归集失败被传到第 4 个参数
 * （即 {@code unknown}），导致退款单永久卡在 REFUNDING，
 * 且垫付金额不入对账池、无人追偿。
 * 参数位置写错不会报编译错误（都是 boolean），因此用测试固定。
 */
class RefundApplyResultSemanticsTest {

    @Test
    @DisplayName("三参构造：既非 unknown 也非归集失败")
    void threeArgIsNeitherUnknownNorCollectFailed() {
        PaymentGateway.RefundApplyResult r =
                new PaymentGateway.RefundApplyResult(false, null, "失败");

        assertFalse(r.unknown(), "三参构造不应把结果标为 unknown");
        assertFalse(r.collectFailed(), "三参构造不应标为归集失败");
    }

    @Test
    @DisplayName("四参构造：第四参是 unknown，不是 collectFailed")
    void fourArgFourthIsUnknown() {
        PaymentGateway.RefundApplyResult unknown =
                new PaymentGateway.RefundApplyResult(false, null, "网络异常", true);

        assertTrue(unknown.unknown(), "第四参 true 应落到 unknown");
        assertFalse(unknown.collectFailed(),
                "第四参 true 不应落到 collectFailed —— 这正是历史上的 bug");
    }

    @Test
    @DisplayName("五参构造：归集失败必须与 unknown 互斥")
    void collectFailedIsIndependentOfUnknown() {
        PaymentGateway.RefundApplyResult collectFailed =
                new PaymentGateway.RefundApplyResult(false, null, "归集失败", false, true);

        assertTrue(collectFailed.collectFailed(), "第五参 true 应落到 collectFailed");
        assertFalse(collectFailed.unknown(),
                "归集失败是明确失败，绝不能同时标为 unknown（否则退款单永久卡住）");
    }

    @Test
    @DisplayName("受理成功：两个标志都必须为 false")
    void acceptedHasNoFlags() {
        PaymentGateway.RefundApplyResult ok =
                new PaymentGateway.RefundApplyResult(true, "U001", null, false, false);

        assertTrue(ok.accepted());
        assertFalse(ok.unknown());
        assertFalse(ok.collectFailed());
    }
}
