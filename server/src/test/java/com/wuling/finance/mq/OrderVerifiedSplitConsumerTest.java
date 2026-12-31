package com.wuling.finance.mq;

import com.rabbitmq.client.Channel;
import com.wuling.common.mq.MqIdempotent;
import com.wuling.finance.divide.OrderDivideService;
import com.wuling.finance.service.LedgerService;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.mockito.Mockito.*;

class OrderVerifiedSplitConsumerTest {
    @Test
    void financialEventMarksConsumedOnlyAfterTheLedgerAndDoesNotUsePreclaim() throws Exception {
        var idempotent=mock(MqIdempotent.class);
        var ledger=mock(LedgerService.class);
        var divide=mock(OrderDivideService.class);
        var channel=mock(Channel.class);
        var properties=new MessageProperties();properties.setDeliveryTag(9L);
        var message=new Message("{\"orderId\":1,\"orderNo\":\"M1\",\"paidAmount\":100,\"itemCount\":1,\"mallOrder\":true,\"lines\":[{\"supplierSubjectId\":2,\"amount\":100,\"costPrice\":30,\"platformCommission\":5,\"quantity\":1}]}".getBytes(StandardCharsets.UTF_8),properties);
        new OrderVerifiedSplitConsumer(idempotent,ledger,divide).onOrderVerified(message,channel);
        var inOrder=inOrder(idempotent,ledger,divide,channel);
        inOrder.verify(idempotent).isConsumed("M1:SPLIT");
        inOrder.verify(ledger).executeSplit(1L,"M1",100L,1,null,null,null,null,null,0L,List.of(new com.wuling.finance.service.SplitCalculator.LineItem(2L,100L,5L,30L,1,0L)),true,null);
        inOrder.verify(divide).divideForOrder(1L,"M1");
        inOrder.verify(idempotent).markConsumed("M1:SPLIT");
        inOrder.verify(channel).basicAck(9L,false);
        verify(idempotent,never()).tryAcquire(anyString());
    }
}
