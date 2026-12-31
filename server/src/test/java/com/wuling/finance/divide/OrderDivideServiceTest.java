package com.wuling.finance.divide;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.security.InternalFundsSigner;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.mapper.SplitSnapshotMapper;
import com.wuling.finance.port.PayoutAccountPort;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import com.wuling.subject.port.SubjectQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OrderDivideServiceTest {
    private static final String SECRET="funding-unit-test-secret-with-enough-bytes";
    private final SettlementRecordMapper mapper = mock(SettlementRecordMapper.class);
    private final MerchantOnboardService onboard = mock(MerchantOnboardService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SubjectQueryPort subjects = mock(SubjectQueryPort.class);
    private final YeepayConfigReader config = mock(YeepayConfigReader.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> requests = new ArrayList<>();
    private final AtomicReference<List<SettlementRecord>> selected = new AtomicReference<>(List.of());
    private final AtomicReference<List<SettlementRecord>> locked = new AtomicReference<>(List.of());
    private MockRestServiceServer remote;
    private RestClient internalClient;
    private OrderDivideService service;

    @SuppressWarnings("unchecked")
    @BeforeEach void setup() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://trade");
        remote = MockRestServiceServer.bindTo(builder).build();
        internalClient = builder.build();
        ObjectProvider<PayoutAccountPort> payout = mock(ObjectProvider.class);
        when(tx.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
        when(mapper.selectList(any())).thenAnswer(ignored -> selected.get());
        when(mapper.selectByOrderIdForUpdate(anyLong())).thenAnswer(ignored -> locked.get());
        when(mapper.updateById(any(SettlementRecord.class))).thenReturn(1);
        when(mapper.update(any(SettlementRecord.class), any())).thenReturn(1);
        when(subjects.findFirstByType("PLATFORM")).thenReturn(1L);
        when(config.platformMerchantNo()).thenReturn("platform");
        when(jdbc.queryForList(contains("fund_merchant_no"), eq(String.class), eq("M1"))).thenReturn(List.of("platform"));
        when(jdbc.queryForList(contains("select channel,fund_merchant_no,transaction_id,amount from payment"),eq("M1")))
                .thenReturn(List.of(Map.of("channel","YEEPAY","fund_merchant_no","platform","transaction_id","TX-M1","amount",10000L)));
        when(jdbc.queryForList(contains("select status,refund_status from orders"),eq(8L))).thenReturn(List.of(Map.of("status","COMPLETED","refund_status","NONE")));
        when(jdbc.queryForObject(contains("select count(*) from refund"),eq(Long.class),eq(8L))).thenReturn(0L);
        when(jdbc.queryForObject(contains("select count(*) from refund_dispatch_history"),eq(Long.class),eq("M1"))).thenReturn(0L);
        when(jdbc.update(contains("divide_status in ('SUCCESS','REVIEW') and update_time<=?"),eq(8L),eq("DV-original"),any(java.time.LocalDateTime.class))).thenReturn(1);
        when(onboard.yeepayMerchantNo(2L)).thenReturn("supplier");
        service = new OrderDivideService(mapper, onboard, internalClient, "yeepay",
                mock(SplitSnapshotMapper.class), 0L, jdbc, payout, subjects, config, tx);
        service.setCallbackSecret(SECRET);
    }

    private SettlementRecord row(long id, long owner, String channel, String state, String existingRequest) {
        SettlementRecord row = new SettlementRecord();
        row.setId(id);
        row.setOrderId(8L);
        row.setOrderNo("M1");
        row.setSubjectId(owner);
        row.setAmount(1000L);
        row.setStatus("SETTLED");
        row.setDivideStatus(state);
        row.setDivideRequestId(existingRequest);
        row.setFundChannel(channel);
        row.setClearingStatus(SettlementRecord.CLEARING_SUCCESS);
        return row;
    }

    private void nextResponse(String merchant, String detailNo) {
        nextClearing(10000L);
        remote.expect(requestTo("http://trade/internal/yeepay/divide"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(request -> requests.add(json.readTree(((MockClientHttpRequest) request).getBodyAsString(StandardCharsets.UTF_8))))
                .andRespond(signedSuccess("{\"accepted\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"" + merchant + "\",\"divideDetailNo\":\"" + detailNo + "\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"}]}"));
    }

    private void nextClearing(long amount) {
        remote.expect(requestTo("http://trade/internal/yeepay/order/clearing/query"))
                .andExpect(content().json("{\"orderNo\":\"M1\",\"merchantNo\":\"platform\",\"transactionId\":\"TX-M1\",\"amount\":10000}"))
                .andRespond(signedSuccess("{\"confirmed\":true,\"orderNo\":\"M1\",\"merchantNo\":\"platform\",\"transactionId\":\"TX-M1\",\"amount\":10000,\"availableAmount\":"+amount+"}"));
    }

    @SuppressWarnings("unchecked")
    private ResponseCreator signedSuccess(String response) {
        return request->{
            String path=request.getURI().getPath();
            String signature=request.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
            String timestamp=request.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER);
            var body=json.readValue(((MockClientHttpRequest)request).getBodyAsString(StandardCharsets.UTF_8),Map.class);
            assertTrue(InternalFundsSigner.verify(SECRET,path,body,timestamp,signature));
            var signed=InternalFundsSigner.signedResponse(SECRET,path,signature,json.readValue(response,Map.class));
            return withSuccess(json.writeValueAsString(signed),MediaType.APPLICATION_JSON).createResponse(request);
        };
    }

    private String requestId(int index) { return requests.get(index).get("divideRequestId").asText(); }

    @Test void noYeepayDivideForWxOrStoredValueOrderEvenWhenGlobalEnabled() {
        selected.set(List.of(row(1L, 2L, "WXPAY", SettlementRecord.DIVIDE_NONE, null),
                row(2L, 2L, "STORED_VALUE", SettlementRecord.DIVIDE_HOLD, null)));
        service.divideForOrder(8L, "M1");
        remote.verify();
        verify(mapper, never()).updateById(any(SettlementRecord.class));
    }

    @Test void partialRequestOnlyMarksRealReceiverAndLaterOnboardUsesDifferentId() {
        SettlementRecord supplier = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_NONE, null);
        SettlementRecord personal = row(2L, 3L, "YEEPAY", SettlementRecord.DIVIDE_NONE, null);
        selected.set(List.of(supplier, personal));
        locked.set(List.of(supplier, personal));
        nextResponse("supplier", "D-supplier");
        nextResponse("promoter", "D-promoter");
        service.divideForOrder(8L, "M1");
        assertEquals(1, requests.get(0).get("receivers").size());
        assertEquals("supplier", requests.get(0).get("receivers").get(0).get("ledgerNo").asText());
        ArgumentCaptor<SettlementRecord> first = ArgumentCaptor.forClass(SettlementRecord.class);
        verify(mapper, atLeastOnce()).updateById(first.capture());
        assertTrue(first.getAllValues().stream().filter(r -> SettlementRecord.DIVIDE_SUCCESS.equals(r.getDivideStatus())).allMatch(r -> r.getId().equals(1L)));
        assertEquals(SettlementRecord.DIVIDE_PENDING_ONBOARD, personal.getDivideStatus());

        // 首次请求已经完成，后续个人入驻后只补其独立记录，不能复用第一批请求号。
        supplier.setDivideRequestId(requestId(0));
        supplier.setDivideStatus(SettlementRecord.DIVIDE_SUCCESS);
        when(onboard.yeepayMerchantNo(3L)).thenReturn("promoter");
        selected.set(List.of(personal));
        service.catchUpDivides(3L);
        assertEquals("promoter", requests.get(1).get("receivers").get(0).get("ledgerNo").asText());
        assertNotEquals(requestId(0), requestId(1));
        remote.verify();
    }

    @Test void historicalKnownRequestIsRetriedWithExactSameId() {
        SettlementRecord row = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_FAIL, "DVM1");
        row.setDivideRequestedAmount(1000L);row.setDivideMerchantNo("platform");row.setDivideReceiverNo("supplier");
        selected.set(List.of(row));
        locked.set(List.of(row));
        nextResponse("supplier", "D1");
        service.divideForOrder(8L, "M1");
        assertEquals("DVM1", requestId(0));
        remote.verify();
    }

    @Test void changedOrUnknownOriginalPayerCannotUseCurrentPlatformForNewDivide() {
        SettlementRecord row = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_NONE, null);
        selected.set(List.of(row));
        locked.set(List.of(row));
        when(jdbc.queryForList(contains("fund_merchant_no"),eq(String.class),eq("M1"))).thenReturn(List.of("old-platform"));
        service.divideForOrder(8L,"M1");
        when(jdbc.queryForList(contains("fund_merchant_no"),eq(String.class),eq("M1"))).thenReturn(List.of());
        service.divideForOrder(8L,"M1");
        remote.verify();
        verify(mapper, never()).updateById(any(SettlementRecord.class));
    }

    @Test void refusesChangingHistoricalRequestReceiverSet() {
        SettlementRecord failed = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_FAIL, "DVM1");
        SettlementRecord success = row(2L, 3L, "YEEPAY", SettlementRecord.DIVIDE_SUCCESS, "DVM1");
        selected.set(List.of(failed));
        locked.set(List.of(failed, success));
        nextClearing(10000L);
        service.divideForOrder(8L, "M1");
        remote.verify();
        verify(mapper, never()).updateById(any(SettlementRecord.class));
    }

    @Test void identicalFreshRecordSetHasStableIdIndependentOfInputOrder() {
        SettlementRecord supplier = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_NONE, null);
        SettlementRecord platform = row(2L, 1L, "YEEPAY", SettlementRecord.DIVIDE_NONE, null);
        selected.set(List.of(supplier, platform));
        locked.set(List.of(supplier, platform));
        nextResponse("platform", "D2");
        nextResponse("platform", "D2");
        service.divideForOrder(8L, "M1");
        selected.set(List.of(platform, supplier));
        service.divideForOrder(8L, "M1");
        assertEquals(requestId(0), requestId(1));
        assertEquals(requests.get(0).get("receivers"), requests.get(1).get("receivers"));
        remote.verify();
    }

    @Test void queryUsesOriginalReceiverAndAmountEvenAfterLocalRefund() {
        SettlementRecord record = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_PROCESSING, "DV-frozen");
        record.setDivideRequestedAmount(1000L);
        record.setDivideReceiverNo("original-receiver");
        record.setDivideMerchantNo("original-merchant");
        record.setAmount(600L);
        selected.set(List.of(record));
        remote.expect(requestTo("http://trade/internal/yeepay/divide/query"))
                .andExpect(content().json("{\"orderId\":\"M1\",\"divideRequestId\":\"DV-frozen\",\"merchantNo\":\"original-merchant\"}"))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"SUCCESS\",\"uniqueDivideNo\":\"Y1\",\"details\":[{\"ledgerNo\":\"original-receiver\",\"divideDetailNo\":\"D1\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"}]}"));
        assertEquals(1, service.reconcileProcessingDivides(10));
        ArgumentCaptor<SettlementRecord> update = ArgumentCaptor.forClass(SettlementRecord.class);
        verify(mapper).update(update.capture(), any());
        assertEquals(SettlementRecord.DIVIDE_SUCCESS,update.getValue().getDivideStatus());
        assertEquals(1000L,update.getValue().getDividedAmount());
        assertEquals("D1",update.getValue().getYeepayDivideDetailNo());
        remote.verify();
    }

    @Test void queryWithWrongAmountRemainsProcessing() {
        SettlementRecord record = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_PROCESSING, "DV-frozen");
        record.setDivideRequestedAmount(1000L);
        record.setDivideReceiverNo("supplier");
        record.setDivideMerchantNo("platform");
        selected.set(List.of(record));
        remote.expect(requestTo("http://trade/internal/yeepay/divide/query"))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"supplier\",\"divideDetailNo\":\"D1\",\"amount\":\"9.99\",\"status\":\"SUCCESS\"}]}"));
        assertEquals(0, service.reconcileProcessingDivides(10));
        verify(mapper,never()).update(any(SettlementRecord.class),any());
        remote.verify();
    }

    @Test void pendingOrUnpostedRefundPreventsAnyNewExternalDivide() {
        var record=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_NONE,null);
        selected.set(List.of(record));locked.set(List.of(record));
        nextClearing(10000L);nextClearing(10000L);
        when(jdbc.queryForList(contains("select status,refund_status from orders"),eq(8L))).thenReturn(List.of(Map.of("status","COMPLETED","refund_status","PENDING")));
        service.divideForOrder(8L,"M1");
        when(jdbc.queryForList(contains("select status,refund_status from orders"),eq(8L))).thenReturn(List.of(Map.of("status","COMPLETED","refund_status","PARTIAL")));
        when(jdbc.queryForObject(contains("select count(*) from refund"),eq(Long.class),eq(8L))).thenReturn(1L);
        service.divideForOrder(8L,"M1");
        remote.verify();
        verify(mapper,never()).updateById(any(SettlementRecord.class));
    }

    @Test void equalAmountRowsForSameMerchantSendAndConfirmOneAggregateExternalDetail() {
        var first=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_NONE,null);
        var second=row(2L,2L,"YEEPAY",SettlementRecord.DIVIDE_NONE,null);
        selected.set(List.of(first,second));locked.set(List.of(first,second));
        nextClearing(10000L);
        remote.expect(requestTo("http://trade/internal/yeepay/divide"))
                .andExpect(request -> requests.add(json.readTree(((MockClientHttpRequest)request).getBodyAsString(StandardCharsets.UTF_8))))
                .andRespond(signedSuccess("{\"accepted\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"supplier\",\"divideDetailNo\":\"D-GROUP\",\"amount\":\"20.00\",\"status\":\"SUCCESS\"}]}"));
        service.divideForOrder(8L,"M1");
        assertEquals(1,requests.get(0).get("receivers").size());
        assertEquals(2000L,requests.get(0).get("receivers").get(0).get("amountFen").asLong());
        ArgumentCaptor<SettlementRecord> changes=ArgumentCaptor.forClass(SettlementRecord.class);
        verify(mapper,times(2)).update(changes.capture(),any());
        for(var change:changes.getAllValues()) {
            assertEquals("D-GROUP",change.getYeepayDivideDetailNo());
            assertEquals(1000L,change.getDividedAmount());
        }
        assertTrue(requestId(0).startsWith("DV2"));
        remote.verify();
    }

    @Test void historicalSuccessWithDifferentDetailBecomesReviewWithoutOverwritingOriginalReceipt() {
        var row=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_SUCCESS,"DV-original");
        row.setDivideMerchantNo("old-platform");row.setDivideReceiverNo("old-supplier");row.setDivideRequestedAmount(1000L);
        row.setDividedAmount(1000L);row.setYeepayDivideDetailNo("ORIGINAL-D");
        selected.set(List.of(row));
        remote.expect(requestTo("http://trade/internal/yeepay/divide/query"))
                .andExpect(content().json("{\"orderId\":\"M1\",\"merchantNo\":\"old-platform\",\"divideRequestId\":\"DV-original\"}"))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"old-supplier\",\"divideDetailNo\":\"OTHER-D\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"}]}"));
        assertEquals(1,service.reconcileConfirmedDivides(10));
        ArgumentCaptor<SettlementRecord> patch=ArgumentCaptor.forClass(SettlementRecord.class);
        verify(mapper).update(patch.capture(),any());
        assertEquals("REVIEW",patch.getValue().getDivideStatus());
        assertNull(patch.getValue().getDivideRequestId());
        assertNull(patch.getValue().getYeepayDivideDetailNo());
        assertNull(patch.getValue().getDividedAmount());
        remote.verify();
    }

    @Test void exactOriginalReceiptCanRestoreReviewOnlyByReadOnlyQuery() {
        var row=row(1L,2L,"YEEPAY","REVIEW","DV-original");
        row.setDivideMerchantNo("old-platform");row.setDivideReceiverNo("old-supplier");row.setDivideRequestedAmount(1000L);
        row.setDividedAmount(1000L);row.setYeepayDivideDetailNo("ORIGINAL-D");
        selected.set(List.of(row));
        remote.expect(requestTo("http://trade/internal/yeepay/divide/query"))
                .andRespond(signedSuccess("{\"supported\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"old-supplier\",\"divideDetailNo\":\"ORIGINAL-D\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"}]}"));
        assertEquals(1,service.reconcileConfirmedDivides(10));
        ArgumentCaptor<SettlementRecord> patch=ArgumentCaptor.forClass(SettlementRecord.class);
        verify(mapper).update(patch.capture(),any());
        assertEquals(SettlementRecord.DIVIDE_SUCCESS,patch.getValue().getDivideStatus());
        remote.verify();
    }

    @Test void retryCandidatesOfDifferentKindsShareQueueAndUnreadyRowsMoveToTail() {
        var failed=row(1L,3L,"YEEPAY",SettlementRecord.DIVIDE_FAIL,null);
        var cleared=row(2L,4L,"YEEPAY",SettlementRecord.DIVIDE_PENDING_CLEARING,null);
        selected.set(List.of(failed,cleared));
        service.retryPendingDivides(2);
        verify(mapper,times(1)).selectList(any());
        verify(jdbc).update(contains("divide_status in ('NONE','FAIL','PENDING_ONBOARD','PENDING_CLEARING','HOLD')"),eq(1L));
        verify(jdbc).update(contains("divide_status in ('NONE','FAIL','PENDING_ONBOARD','PENDING_CLEARING','HOLD')"),eq(2L));
        remote.verify();
    }

    @Test void originalClearingCallbackBeforeSettlementIsRecoveredBySignedQuery() {
        service.onClearingSuccess("M1");
        var item=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_PENDING_CLEARING,null);
        item.setClearingStatus(SettlementRecord.CLEARING_PENDING);
        selected.set(List.of(item));locked.set(List.of(item));
        nextClearing(10000L);nextResponse("supplier","D1");
        assertEquals(1,service.retryPendingDivides(10));
        assertEquals(SettlementRecord.CLEARING_SUCCESS,item.getClearingStatus());
        assertEquals(1,requests.size());remote.verify();
    }

    @Test void clearingCallbackWithDisabledChannelRecordsProofWithoutDispatchingDivide() {
        var item = row(1L, 2L, "YEEPAY", SettlementRecord.DIVIDE_PENDING_CLEARING, null);
        item.setClearingStatus(SettlementRecord.CLEARING_PENDING);
        selected.set(List.of(item));
        locked.set(List.of(item));
        @SuppressWarnings("unchecked") ObjectProvider<PayoutAccountPort> payout = mock(ObjectProvider.class);
        OrderDivideService disabled = new OrderDivideService(mapper, onboard, internalClient, "",
                mock(SplitSnapshotMapper.class), 0L, jdbc, payout, subjects, config, tx);
        disabled.setCallbackSecret(SECRET);
        nextClearing(10000L);

        disabled.onClearingSuccess("M1");

        assertEquals(SettlementRecord.CLEARING_SUCCESS, item.getClearingStatus());
        assertEquals(SettlementRecord.DIVIDE_PENDING_CLEARING, item.getDivideStatus());
        assertTrue(requests.isEmpty());
        remote.verify();
    }

    @Test void insufficientActualClearedBalanceCannotStartExternalDivide() {
        var item=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_NONE,null);
        selected.set(List.of(item));locked.set(List.of(item));nextClearing(999L);
        service.divideForOrder(8L,"M1");
        verify(mapper,never()).updateById(any(SettlementRecord.class));
        remote.verify();
    }

    @Test void evenOneExtraExternalDetailPreventsAnyBatchSuccessWrite() {
        var item=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_NONE,null);
        selected.set(List.of(item));locked.set(List.of(item));nextClearing(10000L);
        remote.expect(requestTo("http://trade/internal/yeepay/divide"))
                .andRespond(signedSuccess("{\"accepted\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"supplier\",\"divideDetailNo\":\"D1\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"},{\"ledgerNo\":\"OTHER\",\"divideDetailNo\":\"D2\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"}]}"));
        service.divideForOrder(8L,"M1");
        verify(mapper,never()).update(any(SettlementRecord.class),any());remote.verify();
    }

    @Test void unsignedInternalSuccessCannotConfirmUnknownExternalDivide() {
        SettlementRecord record=row(1L,2L,"YEEPAY",SettlementRecord.DIVIDE_PROCESSING,"DV-frozen");
        record.setDivideRequestedAmount(1000L);record.setDivideReceiverNo("supplier");record.setDivideMerchantNo("platform");
        selected.set(List.of(record));
        remote.expect(requestTo("http://trade/internal/yeepay/divide/query"))
                .andRespond(withSuccess("{\"supported\":true,\"status\":\"SUCCESS\",\"details\":[{\"ledgerNo\":\"supplier\",\"divideDetailNo\":\"D1\",\"amount\":\"10.00\",\"status\":\"SUCCESS\"}]}",MediaType.APPLICATION_JSON));
        assertEquals(0,service.reconcileProcessingDivides(10));verify(mapper,never()).update(any(SettlementRecord.class),any());remote.verify();
    }
}
