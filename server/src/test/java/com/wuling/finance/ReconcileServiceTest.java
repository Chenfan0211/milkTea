package com.wuling.finance;

import com.wuling.common.alert.AlertChannel;
import com.wuling.finance.mapper.ReconcileIssueMapper;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.finance.mapper.SplitSnapshotMapper;
import com.wuling.finance.service.ReconcileService;
import com.wuling.finance.service.FundingReconcileService;
import com.wuling.finance.entity.ReconcileIssue;
import com.wuling.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

class ReconcileServiceTest {

    @Test
    void fundingIssueRequiresActualEvidenceAndAuditsOperator() {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);
        ReconcileIssueMapper mapper=mock(ReconcileIssueMapper.class);
        FundingReconcileService funding=mock(FundingReconcileService.class);
        ReconcileService service=new ReconcileService(jdbc,mock(SplitSnapshotMapper.class),mock(SettlementRecordMapper.class),mapper,mock(AlertChannel.class));
        service.setFundingReconcile(funding);
        ReconcileIssue issue=new ReconcileIssue();
        issue.setId(9L);
        issue.setStatus("OPEN");
        issue.setFundingKey("FUND_RECEIVABLE:RECOVERY:R1");
        when(mapper.selectById(9L)).thenReturn(issue);
        when(funding.outstanding(issue.getFundingKey())).thenReturn(true);
        assertThrows(BusinessException.class,()->service.resolve(9L,"RESOLVED","P1","已核对",5L));
        verify(mapper,never()).updateById(any(ReconcileIssue.class));
        when(funding.outstanding(issue.getFundingKey())).thenReturn(false);
        assertThrows(BusinessException.class,()->service.resolve(9L,"IGNORED","P1","已核对",5L));
        assertThrows(BusinessException.class,()->service.resolve(9L,"RESOLVED",null,"已核对",5L));
        assertEquals("RESOLVED",service.resolve(9L,"RESOLVED","P1","已核对",5L).getStatus());
        verify(jdbc).update(anyString(),org.mockito.ArgumentMatchers.eq(9L),org.mockito.ArgumentMatchers.eq(5L),org.mockito.ArgumentMatchers.eq("RESOLVE"),org.mockito.ArgumentMatchers.eq("OPEN"),org.mockito.ArgumentMatchers.eq("RESOLVED"),org.mockito.ArgumentMatchers.eq("P1"),org.mockito.ArgumentMatchers.eq("已核对"));
    }

    @Test
    void splitAmountCheckIncludesLeaderAmount() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        ReconcileService service = new ReconcileService(
                jdbcTemplate,
                mock(SplitSnapshotMapper.class),
                mock(SettlementRecordMapper.class),
                mock(ReconcileIssueMapper.class),
                mock(AlertChannel.class));

        service.reconcile();

        ArgumentCaptor<String> sqls = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate, atLeastOnce()).queryForList(sqls.capture());
        assertTrue(sqls.getAllValues().stream()
                        .anyMatch(sql -> sql.contains("s.leader_amount")),
                "商城三方守恒必须把团长金额计入对账合计");
    }
}
