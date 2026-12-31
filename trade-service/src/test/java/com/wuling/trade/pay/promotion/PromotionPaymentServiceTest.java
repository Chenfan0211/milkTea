package com.wuling.trade.pay.promotion;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.security.InternalFundsSigner;
import com.wuling.security.CurrentUser;
import com.wuling.trade.entity.Payment;
import com.wuling.trade.mapper.PaymentMapper;
import com.wuling.trade.pay.wxpay.WxPayParams;
import com.wuling.trade.pay.wxpay.WxPayPrepayResult;
import com.wuling.trade.pay.yeepay.YeepayPaymentGateway;
import com.wuling.trade.port.UserQueryPort;
import com.wuling.trade.service.PaymentGateway;
import com.wuling.trade.service.PaymentGatewayResolver;
import com.wuling.trade.service.PaymentReconcileJob;
import com.wuling.trade.service.PaymentService;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PromotionPaymentServiceTest {
    private static final String ORDER="PRTEST123";
    private static final String SECRET="promotion-payment-unit-test-secret-with-32-bytes";
    private static final String ROOT="http://server/internal/promotion/orders/"+ORDER;
    private static final long AMOUNT=19800;
    private final Map<String,Object> grade=new LinkedHashMap<>();
    private final Map<String,Map<String,Object>> refunds=new LinkedHashMap<>();
    private final PaymentMapper payments=mock(PaymentMapper.class);
    private final PaymentGateway gateway=mock(PaymentGateway.class);
    private final UserQueryPort users=mock(UserQueryPort.class);
    private final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    private final PlatformTransactionManager transactions=mock(PlatformTransactionManager.class);
    private final AtomicInteger commits=new AtomicInteger();
    private final AtomicInteger paidCallbacks=new AtomicInteger();
    private final ObjectMapper json=new ObjectMapper();
    private Payment payment;
    private boolean failPaidResponse;
    private MockRestServiceServer server;
    private RestClient serverClient;
    private PromotionPaymentService service;

    @BeforeEach void setup() {
        grade.putAll(Map.of("orderNo",ORDER,"userId",1L,"amount",AMOUNT,"payStatus","UNPAID","refundable",false));
        when(gateway.channel()).thenReturn("WXPAY");
        when(gateway.fundMerchantNo()).thenReturn("mch");
        when(users.findOpenid(1L)).thenReturn("open1");
        var resolver=new PaymentGatewayResolver(List.of(gateway),"WXPAY");
        when(transactions.getTransaction(any())).thenAnswer(call->new SimpleTransactionStatus());
        doAnswer(call->{commits.incrementAndGet();return null;}).when(transactions).commit(any());
        when(payments.selectOne(any(LambdaQueryWrapper.class))).thenAnswer(call->payment);
        when(payments.updateById(any(Payment.class))).thenAnswer(call->{payment=call.getArgument(0);return 1;});
        when(jdbc.update(anyString(),any(Object[].class))).thenAnswer(call->write(
                (String)call.getRawArguments()[0],(Object[])call.getRawArguments()[1]));
        when(jdbc.queryForList(anyString(),any(Object[].class))).thenAnswer(call->read(
                (String)call.getRawArguments()[0],(Object[])call.getRawArguments()[1]));
        when(jdbc.queryForList(anyString(),eq(String.class),any(Object[].class))).thenAnswer(call->
                refunds.values().stream().filter(r->List.of("RESERVED","READY","UNKNOWN","REFUNDING").contains(r.get("status")))
                        .map(r->(String)r.get("refund_no")).toList());
        var builder=RestClient.builder().baseUrl("http://server");
        server=MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
        server.expect(ExpectedCount.between(0,100),requestTo(ROOT)).andExpect(method(HttpMethod.GET))
                .andRespond(request->signedResponse(request,Map.of(),grade));
        for(String transition:List.of("paid","cancel","refunding","refund-failed","refunded")) {
            server.expect(ExpectedCount.between(0,100),requestTo(ROOT+"/"+transition)).andExpect(method(HttpMethod.POST))
                    .andRespond(request-> {
                        Map<String,Object> body=json.readValue(((MockClientHttpRequest)request).getBodyAsString(),
                                new TypeReference<>(){});
                        Map<String,Object> response=remoteTransition(transition,body);
                        return signedResponse(request,body,response);
                    });
        }
        serverClient=builder.build();
        service=new PromotionPaymentService(payments,resolver,users,serverClient,jdbc,transactions);
        service.setCallbackSecret(SECRET);
    }

    private org.springframework.http.client.ClientHttpResponse signedResponse(org.springframework.http.client.ClientHttpRequest request,Map<String,Object> body,Map<String,Object> response) throws java.io.IOException {
        String path=request.getURI().getPath(),signature=request.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
        assertThat(InternalFundsSigner.verify(SECRET,path,body,request.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER),signature)).isTrue();
        return withSuccess(json.writeValueAsString(InternalFundsSigner.signedResponse(SECRET,path,signature,response)),MediaType.APPLICATION_JSON).createResponse(request);
    }

    @Test void prepayCreatesDurablePaymentBeforeNetworkAndUsesExactPrice() {
        when(gateway.prepayForMiniApp(eq(ORDER),eq(AMOUNT),eq("open1"),anyString(),any(LocalDateTime.class)))
                .thenAnswer(call->{assertThat(commits.get()).isGreaterThan(0);return prepayResult();});
        assertThat(service.prepay(ORDER,1L).getPrepayId()).isEqualTo("real-prepay");
        assertThat(payment.getAmount()).isEqualTo(AMOUNT);
        assertThat(payment.getPrepayId()).isEqualTo("real-prepay");
        assertThat(payment.getStandardStatus()).isEqualTo("PAYING");
        assertThat(payment.getFundMerchantNo()).isEqualTo("mch");
    }

    @Test void yeepayPromotionPrepayUsesForwardedClientIp() {
        YeepayPaymentGateway yeepay=mock(YeepayPaymentGateway.class);
        when(yeepay.channel()).thenReturn("YEEPAY");
        when(yeepay.fundMerchantNo()).thenReturn("mch");
        when(yeepay.prepayForMiniApp(eq(ORDER),eq(AMOUNT),eq("open1"),anyString(),any(LocalDateTime.class),eq("203.0.113.7")))
                .thenReturn(prepayResult());
        var promotion=new PromotionPaymentService(payments,new PaymentGatewayResolver(List.of(yeepay),"YEEPAY"),users,serverClient,jdbc,transactions);
        promotion.setCallbackSecret(SECRET);

        var request=new MockHttpServletRequest();
        request.addHeader("X-Forwarded-For","10.1.0.5, 203.0.113.7, 192.168.1.2");
        request.addHeader("X-Real-IP","203.0.113.8");
        request.setRemoteAddr("10.1.0.6");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        CurrentUser.set(1L);
        try {
            var controller=new PromotionPaymentController(promotion);
            assertThat(controller.prepay(new PromotionPaymentController.Prepay(ORDER)).getData().getPrepayId()).isEqualTo("real-prepay");
            assertThat(payment.getChannel()).isEqualTo("YEEPAY");
            verify(yeepay).prepayForMiniApp(eq(ORDER),eq(AMOUNT),eq("open1"),anyString(),any(LocalDateTime.class),eq("203.0.113.7"));
        } finally {
            RequestContextHolder.resetRequestAttributes();
            CurrentUser.clear();
        }
    }

    @Test void paymentSweepRecoversLostPromotionNotification() throws Exception {
        // 锁定定时扫描的 mapper 业务类型合同，避免共享查单路径正确但从未扫描推广支付。
        var select=PaymentMapper.class.getMethod("selectPayingBatch",long.class,int.class).getAnnotation(Select.class);
        assertThat(String.join(" ",select.value())).contains("biz_type IN ('ORDER','STORED_VALUE','PROMOTION','GIFT_CARD')", "standard_status='PAYING'");
        payment=payment("PAYING");
        when(payments.selectPayingBatch(0L,100)).thenReturn(List.of(payment));
        when(payments.selectById(1L)).thenAnswer(call->payment);
        when(payments.selectByIdForUpdate(1L)).thenAnswer(call->payment);
        when(gateway.queryOrder(ORDER)).thenReturn(query("SUCCESS","TX"));
        var common=new PaymentService(null,payments,null,new PaymentGatewayResolver(List.of(gateway),"WXPAY"),null,null,null,null,null,null,null);
        ReflectionTestUtils.setField(common,"promotionPayments",service);

        assertThat(new PaymentReconcileJob(payments,common,true,100).sweep()).isEqualTo(1);
        assertThat(payment.getStandardStatus()).isEqualTo("PAID");
        assertThat(grade.get("payStatus")).isEqualTo("PAID");
        assertThat(paidCallbacks.get()).isEqualTo(1);
    }

    @Test void prepayFailureKeepsOriginalPaymentRecordAndUnknownCannotCancel() {
        when(gateway.prepayForMiniApp(eq(ORDER),eq(AMOUNT),eq("open1"),anyString(),any(LocalDateTime.class)))
                .thenThrow(new IllegalStateException("network timeout"));
        assertThatThrownBy(()->service.prepay(ORDER,1L)).isInstanceOf(IllegalStateException.class);
        assertThat(payment.getPaymentNo()).isEqualTo("PRPAY-"+ORDER);
        assertThat(commits.get()).isPositive();
        assertThatThrownBy(()->service.cancel(ORDER,1L)).isInstanceOf(BusinessException.class);
        assertThat(grade.get("payStatus")).isEqualTo("UNPAID");
        verify(gateway,never()).closeOrder(anyString());
    }

    @Test void cancellationDoesNotCallGatewayWhenNoPaymentEverReservedAndCanProcessLateMoney() {
        assertThat(service.cancel(ORDER,1L)).containsEntry("payStatus","CANCELLED");
        assertThat(payment.getStandardStatus()).isEqualTo("CLOSED");
        verify(gateway,never()).queryOrder(anyString());
        service.paid(ORDER,"late",AMOUNT,"WXPAY","mch");
        assertThat(payment.getStandardStatus()).isEqualTo("PAID");
        assertThat(payment.getTransactionId()).isEqualTo("late");
        assertThat(grade.get("payStatus")).isEqualTo("PAID");
    }

    @Test void cancelQueryPaidCreditsOriginalOrderInsteadOfClosing() {
        payment=payment("PAYING");
        when(gateway.queryOrder(ORDER)).thenReturn(query("SUCCESS","TX"));
        assertThat(service.cancel(ORDER,1L)).containsEntry("payStatus","PAID");
        assertThat(payment.getTransactionId()).isEqualTo("TX");
        verify(gateway,never()).closeOrder(anyString());
    }

    @Test void existingPaymentMustBeClosedAtGatewayBeforeDomainCancellation() {
        payment=payment("PAYING");
        when(gateway.queryOrder(ORDER)).thenReturn(query("NOTPAY",null));
        when(gateway.closeOrder(ORDER)).thenReturn(false,true);
        assertThatThrownBy(()->service.cancel(ORDER,1L)).isInstanceOf(BusinessException.class);
        assertThat(grade.get("payStatus")).isEqualTo("UNPAID");
        assertThat(service.cancel(ORDER,1L)).containsEntry("payStatus","CANCELLED");
        assertThat(payment.getStandardStatus()).isEqualTo("CLOSED");
    }

    @Test void invalidPaymentCallbackOrDomainErrorNeverMarksLocalPaid() {
        payment=payment("PAYING");
        assertThatThrownBy(()->service.paid(ORDER,"TX",10L,"WXPAY","mch")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->service.paid(ORDER,"TX",AMOUNT,"YEEPAY","mch")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->service.paid(ORDER,"TX",AMOUNT,"WXPAY","other-merchant")).isInstanceOf(BusinessException.class);
        assertThat(paidCallbacks.get()).isZero();
        failPaidResponse=true;
        assertThatThrownBy(()->service.paid(ORDER,"TX",AMOUNT,"WXPAY","mch")).isInstanceOf(RuntimeException.class);
        assertThat(payment.getStandardStatus()).isEqualTo("PAYING");
    }

    @Test void unknownRefundKeepsNumberReplaysSameNumberAndFinalQueryCompletesIt() {
        paid();
        when(gateway.refund(eq(ORDER),anyString(),eq(AMOUNT),eq(AMOUNT),anyString()))
                .thenThrow(new IllegalStateException("unknown refund"))
                .thenReturn(new PaymentGateway.RefundApplyResult(true,"R-1",null));
        String refundNo=(String)service.refund(ORDER,1L,"测试").get("refundNo");
        assertThat(refunds.get(refundNo).get("status")).isEqualTo("UNKNOWN");
        assertThat(payment.getStandardStatus()).isEqualTo("REFUNDING");
        assertThat(service.refund(ORDER,1L,"retry").get("refundNo")).isEqualTo(refundNo);
        verify(gateway,times(2)).refund(ORDER,refundNo,AMOUNT,AMOUNT,"测试");
        assertThat(refunds).hasSize(1);
        when(gateway.queryRefundVerifiedAmount(eq(ORDER),eq(refundNo),anyLong())).thenReturn("SUCCESS");
        service.reconcileRefunds();
        assertThat(payment.getStandardStatus()).isEqualTo("REFUNDED");
        assertThat(refunds.get(refundNo).get("status")).isEqualTo("SUCCESS");
        assertThat(grade.get("payStatus")).isEqualTo("REFUNDED");
    }

    @Test void verifiedRefundRejectsWrongOrderAmountOrChannel() {
        paid();
        when(gateway.refund(eq(ORDER),anyString(),eq(AMOUNT),eq(AMOUNT),anyString()))
                .thenReturn(new PaymentGateway.RefundApplyResult(true,"R-2",null));
        String id=(String)service.refund(ORDER,1L,"refund").get("refundNo");
        assertThatThrownBy(()->service.refundResultVerified("PRWRONG",id,AMOUNT,AMOUNT,"WXPAY","mch",true))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->service.refundResultVerified(ORDER,id,1L,AMOUNT,"WXPAY","mch",true))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->service.refundResultVerified(ORDER,id,AMOUNT,1L,"WXPAY","mch",true))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->service.refundResultVerified(ORDER,id,AMOUNT,AMOUNT,"YEEPAY","mch",true))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->service.refundResultVerified(ORDER,id,AMOUNT,AMOUNT,"WXPAY","other-merchant",true)).isInstanceOf(BusinessException.class);
        assertThat(refunds.get(id).get("status")).isEqualTo("REFUNDING");
        service.refundResultVerified(ORDER,id,AMOUNT,AMOUNT,"WXPAY","mch",true);
        service.refundResultVerified(ORDER,id,AMOUNT,AMOUNT,"WXPAY","mch",true);
        assertThat(refunds.get(id).get("status")).isEqualTo("SUCCESS");
    }

    @Test void remoteRefundReservationRecoversOriginalRefundNumberWithoutResubmission() {
        paid();
        grade.put("payStatus","REFUNDING");
        grade.put("refundNo","PRRREMOTE");
        grade.put("refundable",false);
        when(gateway.queryRefundVerifiedAmount(eq(ORDER),eq("PRRREMOTE"),anyLong())).thenReturn("SUCCESS");
        assertThat(service.refund(ORDER,1L,"recover")).containsEntry("refundNo","PRRREMOTE").containsEntry("status","SUCCESS");
        verify(gateway,never()).refund(anyString(),anyString(),anyLong(),anyLong(),anyString());
        assertThat(payment.getStandardStatus()).isEqualTo("REFUNDED");
    }

    @Test void onlyExplicitFirstAttemptRejectionReleasesRefundReservation() {
        paid();
        when(gateway.refund(eq(ORDER),anyString(),eq(AMOUNT),eq(AMOUNT),anyString()))
                .thenReturn(new PaymentGateway.RefundApplyResult(false,null,"rejected",false))
                .thenReturn(new PaymentGateway.RefundApplyResult(true,"R-3",null));
        var denied=service.refund(ORDER,1L,"first");
        assertThat(denied.get("status")).isEqualTo("FAILED");
        assertThat(grade.get("payStatus")).isEqualTo("PAID");
        assertThat(payment.getStandardStatus()).isEqualTo("PAID");
        var retry=service.refund(ORDER,1L,"retry");
        assertThat(retry.get("refundNo")).isNotEqualTo(denied.get("refundNo"));
        assertThat(retry.get("status")).isEqualTo("REFUNDING");
    }

    private void paid() {
        payment=payment("PAID");
        payment.setTransactionId("TX");
        grade.put("payStatus","PAID");
        grade.put("transactionId","TX");
        grade.put("refundable",true);
    }

    private Payment payment(String status) {
        Payment p=new Payment();
        p.setId(1L);
        p.setOrderNo(ORDER);
        p.setPaymentNo("PRPAY-"+ORDER);
        p.setBizType(Payment.BIZ_PROMOTION);
        p.setAmount(AMOUNT);
        p.setChannel("WXPAY");
        p.setStandardStatus(status);
        p.setPayerOpenid("open1");
        p.setFundMerchantNo("mch");
        return p;
    }

    private PaymentGateway.PaymentQueryResult query(String status,String transactionId) {
        return new PaymentGateway.PaymentQueryResult(status,null,transactionId,AMOUNT,ORDER,"CNY","mch","app","open1");
    }

    private WxPayPrepayResult prepayResult() {
        WxPayParams params=new WxPayParams();
        params.setPackageValue("prepay_id=real");
        params.setSignType("RSA");
        params.setNonceStr("nonce");
        params.setTimeStamp("1000000");
        params.setPaySign("signature");
        WxPayPrepayResult result=new WxPayPrepayResult();
        result.setPrepayId("real-prepay");
        result.setParams(params);
        return result;
    }

    private Map<String,Object> remoteTransition(String action,Map<String,Object> data) {
        switch(action){
            case "paid" -> {
                paidCallbacks.incrementAndGet();
                if(failPaidResponse)return Map.of("code",400,"message","金额错误");
                grade.put("payStatus","PAID");
                grade.put("refundable",true);
                grade.put("transactionId",data.get("transactionId"));
            }
            case "cancel" -> grade.put("payStatus","CANCELLED");
            case "refunding" -> {
                assertThat(data.get("amount")).isEqualTo((int)AMOUNT);
                grade.put("payStatus","REFUNDING");
                grade.put("refundNo",data.get("refundNo"));
                grade.put("refundable",false);
            }
            case "refund-failed" -> {
                grade.put("payStatus","PAID");
                grade.put("refundable",true);
            }
            case "refunded" -> {
                grade.put("payStatus","REFUNDED");
                grade.put("refundNo",data.get("refundNo"));
                grade.put("refundable",false);
            }
        }
        return grade;
    }

    private int write(String sql,Object[] args) {
        if(sql.startsWith("INSERT IGNORE INTO payment")) {
            if(payment!=null)return 0;
            payment=payment((String)args[6]);
            payment.setAmount((Long)args[3]);
            payment.setChannel((String)args[4]);
            payment.setThirdStatus((String)args[5]);
            payment.setPayerOpenid((String)args[7]);
            payment.setFundMerchantNo((String)args[8]);
            return 1;
        }
        if(sql.startsWith("INSERT")&&sql.contains("promotion_purchase_refund")) {
            String id=(String)args[0];
            if(refunds.containsKey(id))return 0;
            String state=sql.contains("'READY'")?"READY":"RESERVED";
            refunds.put(id,new LinkedHashMap<>(Map.of("refund_no",id,"order_no",args[1],"amount",args[2],
                    "status",state,"reason",args[3])));
            return 1;
        }
        if(sql.startsWith("UPDATE promotion_purchase_refund SET status='READY'")) {
            var row=refunds.get((String)args[0]);
            if("FAILED".equals(row.get("status")))row.put("status","READY");
            return 1;
        }
        if(sql.startsWith("UPDATE promotion_purchase_refund SET status=?")) {
            refunds.get((String)args[1]).put("status",args[0]);return 1;
        }
        if(sql.startsWith("UPDATE promotion_purchase_refund SET update_time"))return 1;
        throw new AssertionError("Unexpected update: "+sql);
    }

    private List<Map<String,Object>> read(String sql,Object[] args) {
        if(sql.contains("WHERE refund_no")) {
            var row=refunds.get((String)args[0]);return row==null?List.of():List.of(new LinkedHashMap<>(row));
        }
        if(sql.contains("WHERE order_no")) {
            return refunds.values().stream().filter(row->row.get("order_no").equals(args[0]))
                    .map(row->(Map<String,Object>)new LinkedHashMap<>(row)).toList();
        }
        throw new AssertionError("Unexpected query: "+sql);
    }
}
