package com.wuling.finance.divide;

import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.service.ReconcileService;
import com.wuling.finance.yeepay.YeepayConfigReader;
import com.wuling.subject.onboard.MerchantOnboardService;
import com.wuling.subject.port.SubjectQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DivideRefundServiceTest {
    private final SettlementRecordMapper mapper = mock(SettlementRecordMapper.class);
    private final MerchantOnboardService onboard = mock(MerchantOnboardService.class);
    private final ReconcileService reconcile = mock(ReconcileService.class);
    private final SubjectQueryPort subjects = mock(SubjectQueryPort.class);
    private final YeepayConfigReader config = mock(YeepayConfigReader.class);
    private DivideRefundService service;

    @SuppressWarnings("unchecked")
    @BeforeEach void setup() {
        ObjectProvider<ReconcileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(reconcile);
        when(subjects.findFirstByType("PLATFORM")).thenReturn(1L);
        when(config.platformMerchantNo()).thenReturn("platform");
        when(onboard.yeepayMerchantNo(2L)).thenReturn("supplier");
        when(onboard.yeepayMerchantNo(3L)).thenReturn("promoter");
        service = new DivideRefundService(mapper, onboard, provider, subjects, config, "yeepay");
    }

    private SettlementRecord record(long id, long subjectId, long net, long refunded, String status, long divided) {
        SettlementRecord row = new SettlementRecord();
        row.setId(id);
        row.setOrderNo("M1");
        row.setSubjectId(subjectId);
        row.setAmount(net);
        row.setRefundedAmount(refunded);
        row.setDivideStatus(status);
        row.setDividedAmount(divided);
        row.setDivideMerchantNo("platform");
        row.setDivideReceiverNo(subjectId==1L?"platform":subjectId==2L?"supplier":"promoter");
        row.setDivideRequestId("DR"+id);
        row.setDivideRequestedAmount(divided);
        row.setYeepayDivideDetailNo("D" + id);
        row.setStatus("SETTLED");
        return row;
    }

    private Map<String, Object> amounts(List<Map<String, Object>> detail) {
        return detail.stream().filter(row -> row.containsKey("amount"))
                .collect(Collectors.toMap(row -> String.valueOf(row.get("ledgerNo")), row -> row.get("amount")));
    }

    @Test void exactSkuCostAndCommissionOverrideProportionalShare() {
        when(mapper.selectList(any())).thenReturn(List.of(
                record(1, 1, 3500, 0, SettlementRecord.DIVIDE_SUCCESS, 3500),
                record(2, 2, 4500, 0, SettlementRecord.DIVIDE_SUCCESS, 4500),
                record(3, 3, 2000, 0, SettlementRecord.DIVIDE_SUCCESS, 2000)));
        var detail = service.buildDivideBackDetail(1L, 4000L, null, Map.of(2L, 1000L, 3L, 800L), 2200L, "R1");
        assertEquals(Map.of("platform", "22.00", "supplier", "10.00", "promoter", "8.00"), amounts(detail));
    }

    @Test void usesCurrentNetAmountWithoutSubtractingPriorRefundsAgain() {
        when(mapper.selectList(any())).thenReturn(List.of(
                record(1, 2, 700L, 300L, SettlementRecord.DIVIDE_SUCCESS, 1000L)));
        var detail = service.buildDivideBackDetail(1L, 700L, null, Map.of(2L, 700L), 0L, "R2");
        assertEquals(Map.of("supplier", "7.00"), amounts(detail));
    }

    @Test void mixedDividedAndUndividedRowsForSameSubjectSplitExactShare() {
        when(mapper.selectList(any())).thenReturn(List.of(
                record(1, 2, 400L, 0L, SettlementRecord.DIVIDE_SUCCESS, 400L),
                record(2, 2, 600L, 0L, SettlementRecord.DIVIDE_HOLD, 0L)));
        var detail = service.buildDivideBackDetail(1L, 500L, null, Map.of(2L, 500L), 0L, "R3");
        assertEquals(Map.of("supplier", "2.00"), amounts(detail));
        assertTrue(detail.contains(Map.of("ledgerNo", "platform", "divBackAccountType", "DIVIDE_ACCOUNT")));
    }

    @Test void capsAtNetAndActualDividedAmountAndRecordsUncoveredDifference() {
        when(mapper.selectList(any())).thenReturn(List.of(record(1, 2, 600L, 400L, SettlementRecord.DIVIDE_SUCCESS, 450L)));
        assertThrows(IllegalStateException.class,()->service.buildDivideBackDetail(1L, 1000L, null, Map.of(2L, 1000L), 0L, "R4"));
        verify(reconcile).recordOnce(anyString(), eq("M1"), eq("R4"), anyString(), anyString(), eq(400L));
    }

    @Test void doesNotCollectMoreThanConsumerRefundWhenPlatformNetIncreases() {
        when(mapper.selectList(any())).thenReturn(List.of(
                record(1, 2, 1000L, 0L, SettlementRecord.DIVIDE_SUCCESS, 1000L),
                record(2, 3, 800L, 0L, SettlementRecord.DIVIDE_SUCCESS, 800L)));
        var detail = service.buildDivideBackDetail(1L, 1000L, null, Map.of(2L, 1000L, 3L, 800L), -800L, "R5");
        long total = detail.stream().mapToLong(row -> new java.math.BigDecimal(String.valueOf(row.get("amount"))).movePointRight(2).longValueExact()).sum();
        assertEquals(1000L, total);
        verify(reconcile).recordOnce(anyString(), eq("M1"), eq("R5"), anyString(), anyString(), eq(800L));
    }

    @Test void historicalRatioEntryRemainsAvailable() {
        when(mapper.selectList(any())).thenReturn(List.of(
                record(1, 2, 1000L, 0L, SettlementRecord.DIVIDE_SUCCESS, 1000L),
                record(2, 3, 1000L, 0L, SettlementRecord.DIVIDE_SUCCESS, 1000L)));
        assertEquals(Map.of("supplier", "5.00", "promoter", "5.00"), amounts(service.buildDivideBackDetail(1L, 1000L, 5000)));
    }

    @Test void originalMerchantAndReceiverRemainEvenAfterCurrentConfigChange() {
        var divided=record(1,2,500,0,SettlementRecord.DIVIDE_SUCCESS,500);
        divided.setDivideMerchantNo("old-platform");divided.setDivideReceiverNo("old-supplier");
        var held=record(2,2,500,0,SettlementRecord.DIVIDE_HOLD,0);
        held.setDivideMerchantNo("old-platform");
        when(mapper.selectList(any())).thenReturn(List.of(divided,held));
        var detail=service.buildDivideBackDetail(1L,1000L,null,Map.of(2L,1000L),0L,"R7","old-platform");
        assertEquals(Map.of("old-supplier","5.00"),amounts(detail));
        assertTrue(detail.contains(Map.of("ledgerNo","old-platform","divBackAccountType","DIVIDE_ACCOUNT")));
        divided.setDivideReceiverNo(null);
        assertThrows(IllegalStateException.class,()->service.buildDivideBackDetail(1L,1000L,null,Map.of(2L,1000L),0L,"R7","old-platform"));
    }

    @Test void missingActualDivideAmountOrPendingRequestNeverBecomesVerifiedEmptyRefund() {
        var divided=record(1,2,500,0,SettlementRecord.DIVIDE_SUCCESS,500);
        divided.setDividedAmount(null);
        when(mapper.selectList(any())).thenReturn(List.of(divided));
        assertThrows(IllegalStateException.class,()->service.buildDivideBackDetail(1L,500L,null,Map.of(2L,500L),0L,"R8","platform"));
        divided.setDivideStatus(SettlementRecord.DIVIDE_PROCESSING);
        var controller=new DivideRefundInternalController(service);
        String secret="funding-unit-test-secret-with-enough-bytes",path="/internal/yeepay/refund/divide-back-detail";
        controller.setCallbackSecret(secret);
        var body=Map.<String,Object>of("orderId",1L,"refundAmountFen",500L,"merchantNo","platform");
        var proof=com.wuling.common.security.InternalFundsSigner.sign(secret,path,body);
        var result=controller.buildDetail(body,proof.timestamp(),proof.signature());
        assertEquals(false,result.get("verified"));
        divided.setDivideStatus(SettlementRecord.DIVIDE_HOLD);
        result=controller.buildDetail(body,proof.timestamp(),proof.signature());
        assertEquals(true,result.get("verified"));
        assertEquals(List.of(),result.get("detail"));
    }

    @Test void verifiedAggregateOriginalDetailCollectsCurrentLocalSharesOnlyOnce() {
        var first=record(1,2,400L,100L,SettlementRecord.DIVIDE_SUCCESS,500L);
        var second=record(2,2,500L,0L,SettlementRecord.DIVIDE_SUCCESS,500L);
        for(var row:List.of(first,second)) {
            row.setDivideRequestId("DV2"+"a".repeat(32));
            row.setYeepayDivideDetailNo("GROUP_DETAIL");
        }
        when(mapper.selectList(any())).thenReturn(List.of(first,second));
        var detail=service.buildDivideBackDetail(1L,900L,null,Map.of(2L,900L),0L,"R9","platform");
        assertEquals(List.of(Map.of("ledgerNo","supplier","amount","9.00","divideDetailNo","GROUP_DETAIL")),detail);
        second.setDivideRequestId("DV2"+"b".repeat(32));
        assertThrows(IllegalStateException.class,()->service.buildDivideBackDetail(1L,900L,null,Map.of(2L,900L),0L,"R9","platform"));
    }
}
