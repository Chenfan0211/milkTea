package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.trade.pay.giftcard.GiftCardRefundService;
import com.wuling.trade.service.RefundService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.client.RestClient;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link YeepayNotifyService#handleRefundNotify} 回归测试。
 *
 * <p><b>为什么必须有这组测试</b>：退款结果通知是易宝资金链路上
 * 最容易「静默失败」的一环 ——
 * <ul>
 *   <li>端点缺失时易宝只重试 9 次就放弃，退款单永久卡在 REFUNDING；</li>
 *   <li>状态判断写错时，处理中的通知会被误判为失败，导致用户退款被错误关闭；</li>
 *   <li>业务号取错字段时，找不到退款单，异常被 catch 后仍回 SUCCESS，
 *       易宝不再重试，同样永久卡住。</li>
 * </ul>
 * 这三类问题在联调时都不容易发现，因此用测试把行为固定下来。
 */
class YeepayRefundNotifyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RefundService refundService;
    private GiftCardRefundService giftCardRefundService;
    private YeepayNotifyService notifyService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        refundService = mock(RefundService.class);
        ObjectProvider<RefundService> refundProvider = mock(ObjectProvider.class);
        when(refundProvider.getIfAvailable()).thenReturn(refundService);

        ObjectProvider<com.wuling.trade.service.PaymentService> paymentProvider =
                mock(ObjectProvider.class);
        giftCardRefundService = mock(GiftCardRefundService.class);
        ObjectProvider<GiftCardRefundService> giftCardProvider = mock(ObjectProvider.class);
        when(giftCardProvider.getIfAvailable()).thenReturn(giftCardRefundService);

        RestClient restClient = mock(RestClient.class);
        notifyService = new YeepayNotifyService(restClient, paymentProvider, refundProvider, giftCardProvider);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    @Test
    @DisplayName("退款成功通知：按原订单和退款号查证")
    void refundSuccessAdvancesToSuccess() throws Exception {
        JsonNode root = json("""
                {"orderId":"O1","refundRequestId":"RF20261127001","status":"SUCCESS","uniqueRefundNo":"U001"}
                """);

        notifyService.handleRefundNotify(root, root.toString());

        verify(refundService).reconcileRefundNotification("O1","RF20261127001","YEEPAY");
    }

    @Test
    void giftCardRefundResultUsesOriginalGiftCardOrderRatherThanOrdinaryRefundService() throws Exception {
        JsonNode root = json("""
                {"orderId":"GC20261127001","refundRequestId":"GR20261127001","status":"SUCCESS","uniqueRefundNo":"YP-R"}
                """);
        notifyService.handleRefundNotify(root, root.toString());

        verify(giftCardRefundService).reconcileRefundNotification("GC20261127001", "GR20261127001", "YEEPAY", "YP-R");
        verify(refundService, never()).reconcileRefundNotification(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("退款失败通知：原号查证后才能推进")
    void refundFailedCarriesReason() throws Exception {
        JsonNode root = json("""
                {"orderId":"O2","refundRequestId":"RF20261127002","status":"FAILED","failReason":"余额不足"}
                """);

        notifyService.handleRefundNotify(root, root.toString());

        verify(refundService).reconcileRefundNotification("O2","RF20261127002","YEEPAY");
    }

    @Test
    @DisplayName("退款处理中：不推进任何状态（避免误判终态）")
    void refundProcessingDoesNotAdvance() throws Exception {
        JsonNode root = json("""
                {"refundRequestId":"RF20261127003","status":"PROCESSING"}
                """);

        notifyService.handleRefundNotify(root, root.toString());

        // 关键：PROCESSING 不是终态，任何推进都是错的
        verify(refundService, never()).reconcileRefundNotification(anyString(),anyString(),anyString());
    }

    @Test
    @DisplayName("缺少退款业务号：不推进（避免 null 定位不到单据）")
    void missingRefundNoDoesNotAdvance() throws Exception {
        JsonNode root = json("""
                {"status":"SUCCESS"}
                """);

        notifyService.handleRefundNotify(root, root.toString());

        verify(refundService, never()).reconcileRefundNotification(anyString(),anyString(),anyString());
    }

    @Test
    @DisplayName("ABNORMAL / CLOSED 通知都须原号查证，不直接覆盖终态")
    void abnormalAndClosedAreFailure() throws Exception {
        for (String status : new String[]{"ABNORMAL", "CLOSED"}) {
            RefundService svc = mock(RefundService.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<RefundService> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(svc);
            @SuppressWarnings("unchecked")
            ObjectProvider<com.wuling.trade.service.PaymentService> payProvider =
                    mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<GiftCardRefundService> giftProvider = mock(ObjectProvider.class);
            YeepayNotifyService ns = new YeepayNotifyService(mock(RestClient.class), payProvider, provider, giftProvider);

            JsonNode root = json("{\"orderId\":\"O3\",\"refundRequestId\":\"RF-" + status + "\",\"status\":\"" + status + "\"}");
            ns.handleRefundNotify(root, root.toString());

            verify(svc).reconcileRefundNotification("O3","RF-"+status,"YEEPAY");
        }
    }
}
