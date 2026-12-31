package com.wuling.marketing.internal;

import com.wuling.marketing.entity.GiftCardOrder;
import com.wuling.marketing.entity.GiftCardRefund;
import com.wuling.marketing.service.GiftCardService;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GiftCardInternalControllerTest {

    @Test
    void findByOrderNoReturnsLatestRefundStatus() {
        GiftCardService service = mock(GiftCardService.class);
        GiftCardOrder order = new GiftCardOrder();
        order.setOrderNo("GC202609260001");
        order.setUserId(7L);
        order.setDenominationId(11L);
        order.setAmount(9000L);
        order.setPayStatus("PAID");
        order.setStatus("PAID");
        order.setVerifyStatus("UNVERIFIED");
        order.setRefundStatus("REFUNDING");
        when(service.requireByOrderNo("GC202609260001")).thenReturn(order);

        Map<String, Object> body = new GiftCardInternalController(service)
                .findByOrderNo("GC202609260001");

        assertEquals("REFUNDING", body.get("refundStatus"));
    }

    @Test
    void reconciliationReadsOriginalRefundIdentityAndAmount() {
        GiftCardService service = mock(GiftCardService.class);
        GiftCardRefund refund = new GiftCardRefund();
        refund.setId(12L);
        refund.setOrderNo("GC202609260001");
        refund.setRefundNo("GR202609260001");
        refund.setAmount(8800L);
        refund.setStatus("REFUNDING");
        when(service.requireRefund(refund.getOrderNo(), refund.getRefundNo())).thenReturn(refund);
        when(service.isLatestRefund(refund)).thenReturn(true);
        when(service.refundsToReconcile(11)).thenReturn(List.of(refund));
        var controller = new GiftCardInternalController(service);

        Map<String, Object> original = controller.refund(refund.getOrderNo(), refund.getRefundNo());
        assertEquals(refund.getRefundNo(), original.get("refundNo"));
        assertEquals(8800L, original.get("amount"));
        assertEquals(true, original.get("latest"));
        assertEquals(List.of(original.get("id")), ((List<?>) controller.refundsToReconcile(11).get("items")).stream()
                .map(item -> ((Map<?, ?>) item).get("id")).toList());
    }
}
