package com.wuling.trade.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.mq.MqConstants;
import com.wuling.common.mq.MqProducer;
import com.wuling.common.mq.event.OrderVerifiedEvent;
import com.wuling.common.outbox.OutboxService;
import com.wuling.trade.dto.VerifyRequest;
import com.wuling.trade.entity.Order;
import com.wuling.trade.entity.OrderItem;
import com.wuling.trade.entity.VerifyRecord;
import com.wuling.trade.mapper.OrderItemMapper;
import com.wuling.trade.mapper.OrderMapper;
import com.wuling.trade.mapper.VerifyRecordMapper;
import com.wuling.trade.port.ProductQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VerifyServiceStatusTest {

    private static final String ORDER_NO = "O202609260001";
    private static final String PICKUP_CODE = "P001";

    private OrderMapper orderMapper;
    private OrderItemMapper orderItemMapper;
    private VerifyRecordMapper verifyRecordMapper;
    private OrderService orderService;
    private OutboxService outboxService;
    private VerifyService service;

    @BeforeEach
    void setUp() {
        orderMapper = mock(OrderMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        verifyRecordMapper = mock(VerifyRecordMapper.class);
        orderService = mock(OrderService.class);
        outboxService = mock(OutboxService.class);
        service = new VerifyService(
                orderMapper,
                orderItemMapper,
                verifyRecordMapper,
                orderService,
                mock(ProductQueryPort.class),
                outboxService);
    }

    @Test
    void paidOrderCanBeVerified() {
        Order order = order(OrderService.STATUS_PAID, null);
        order.setSplitRuleId(1L);order.setSplitRuleSnapshot("{\"ruleId\":1}");
        var item=new OrderItem();item.setProductId("P1");item.setQuantity(1);item.setSupplierSubjectId(77L);item.setCostPrice(200L);item.setPlatformCommission(30L);item.setSubTotal(1000L);
        when(orderMapper.selectOne(any(Wrapper.class))).thenReturn(order);
        when(orderItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));

        VerifyService.VerifyResult result = service.verify(request());

        assertTrue(result.isSuccess());
        verify(orderService).markVerified(eq(order), any(LocalDateTime.class));
        verify(verifyRecordMapper).insert(any(VerifyRecord.class));
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outboxService).enqueue(
                eq("ORDER"),
                eq(ORDER_NO),
                eq("ORDER_VERIFIED_SPLIT"),
                eq(MqConstants.FINANCE_SPLIT_ROUTING_KEY),
                eq(ORDER_NO),
                payload.capture());
        OrderVerifiedEvent event = (OrderVerifiedEvent) payload.getValue();
        assertEquals(ORDER_NO, event.getOrderNo());
        assertEquals(1000L, event.getPaidAmount());
    }

    @Test
    void verificationUsesPurchasedFinancialSnapshotEvenWhenProductNoLongerExists() {
        var order=order(OrderService.STATUS_PAID,null);
        order.setSplitRuleId(12L);
        order.setSplitRuleSnapshot("{\"ruleId\":12,\"storeRatio\":10,\"channelRatio\":20,\"investorRatio\":30}");
        var item=new OrderItem();item.setProductId("REMOVED-PRODUCT");item.setSupplierSubjectId(77L);
        item.setCostPrice(103L);item.setPlatformCommission(11L);item.setQuantity(2);item.setSubTotal(1000L);
        when(orderMapper.selectOne(any(Wrapper.class))).thenReturn(order);
        when(orderItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));
        assertTrue(service.verify(request()).isSuccess());
        ArgumentCaptor<Object> payload=ArgumentCaptor.forClass(Object.class);
        verify(outboxService).enqueue(eq("ORDER"),eq(ORDER_NO),eq("ORDER_VERIFIED_SPLIT"),eq(MqConstants.FINANCE_SPLIT_ROUTING_KEY),eq(ORDER_NO),payload.capture());
        var event=(OrderVerifiedEvent)payload.getValue();
        assertEquals(12L,event.getSplitRuleId());
        assertEquals(10,event.getSplitRuleSnapshot().getStoreRatio());
        assertEquals(77L,event.getLines().get(0).getSupplierSubjectId());
        assertEquals(103L,event.getLines().get(0).getCostPrice());
        assertEquals(11L,event.getLines().get(0).getPlatformCommission());
    }

    @Test
    void exchangeVerificationEnqueuesOutboxEventAfterRecordInsert() {
        VerifyRequest request = request();
        request.setType("EXCHANGE");
        request.setCode("EX-20260927");

        VerifyService.VerifyResult result = service.verify(request);

        assertTrue(result.isSuccess());
        verify(verifyRecordMapper).insert(any(VerifyRecord.class));
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outboxService).enqueue(
                eq("EXCHANGE_ORDER"),
                eq("EX-20260927"),
                eq("EXCHANGE_VERIFIED"),
                eq(MqConstants.EXCHANGE_VERIFY_ROUTING_KEY),
                eq("EX-20260927"),
                payload.capture());
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> event = (java.util.Map<String, Object>) payload.getValue();
        assertEquals("EX-20260927", event.get("pickupCode"));
        verifyNoInteractions(orderMapper, orderItemMapper, orderService);
    }
    @Test
    void refundPendingOrderCannotBeVerified() {
        assertRejected(order(OrderService.STATUS_PAID, "PENDING"));
    }

    @Test
    void completedOrderCannotBeVerifiedAgain() {
        assertRejected(order(OrderService.STATUS_COMPLETED, null));
    }

    @Test
    void canceledOrderCannotBeVerified() {
        assertRejected(order(OrderService.STATUS_CANCELED, "REFUNDED"));
    }

    @Test
    void legacyVerifiedStatusCannotBeVerified() {
        assertRejected(order("VERIFIED", null));
    }

    private void assertRejected(Order order) {
        when(orderMapper.selectOne(any(Wrapper.class))).thenReturn(order);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.verify(request()));

        assertEquals(ResultCode.BAD_REQUEST, ex.getCode());
        verifyNoInteractions(orderService, orderItemMapper, verifyRecordMapper, outboxService);
    }

    private VerifyRequest request() {
        VerifyRequest request = new VerifyRequest();
        request.setType("ORDER");
        request.setCode(PICKUP_CODE);
        request.setOperator("tester");
        request.setDevice("unit-test");
        return request;
    }

    private Order order(String status, String refundStatus) {
        Order order = new Order();
        order.setId(1L);
        order.setOrderNo(ORDER_NO);
        order.setStoreSubjectId(9L);
        order.setPickupCode(PICKUP_CODE);
        order.setPaidAmount(1000L);
        order.setStatus(status);
        order.setRefundStatus(refundStatus);
        return order;
    }
}
