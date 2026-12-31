package com.wuling.finance.port;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RemotePayoutAdapter} 单元测试：网络异常时保留处理中状态，等渠道明确结果。
 */
class RemotePayoutAdapterTest {

    @Test
    void transferKeepsFundsFrozenOnDownstreamError() {
        RestClient restClient = mock(RestClient.class);
        RestClient.RequestBodyUriSpec uriSpec = mock(RestClient.RequestBodyUriSpec.class);
        when(restClient.post()).thenReturn(uriSpec);
        // uri() 这一步就抛异常，模拟下游不可用
        when(uriSpec.uri(anyString())).thenThrow(new RuntimeException("下游不可用"));

        RemotePayoutAdapter adapter = new RemotePayoutAdapter(restClient);
        org.springframework.test.util.ReflectionTestUtils.setField(adapter,"payoutSecret","test-funds-secret-32bytes-or-longer");
        PayoutPort.PayoutResult result = adapter.transfer("WD1", 500L,
                PayoutPort.Payee.ofWx(7L, 21L), "测试");

        assertTrue(result.accepted(), "无法确认是否已出款时应保持处理中");
        assertFalse(result.immediatePaid());
        assertTrue(result.failReason().contains("下游不可用"), "失败原因要透传，便于排查");
    }

    @Test void signedReceiptFromAnotherWithdrawalNeverReleasesFunds() {
        String secret="test-funds-secret-32bytes-or-longer";
        var builder=RestClient.builder().baseUrl("http://trade.test");
        var mockServer=org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
        String path="/internal/payout/apply";
        mockServer.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("http://trade.test"+path))
                .andRespond(request->{
                    String signature=request.getHeaders().getFirst(com.wuling.common.security.InternalFundsSigner.SIGNATURE_HEADER);
                    org.junit.jupiter.api.Assertions.assertNotNull(signature);
                    var response=com.wuling.common.security.InternalFundsSigner.signedResponse(secret,path,signature,
                            java.util.Map.of("accepted",false,"channel","WXPAY","withdrawNo","OLD","amountFen",500L,"immediatePaid",false));
                    return org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(response),org.springframework.http.MediaType.APPLICATION_JSON).createResponse(request);
                });
        var adapter=new RemotePayoutAdapter(builder.build());
        org.springframework.test.util.ReflectionTestUtils.setField(adapter,"payoutSecret",secret);
        var result=adapter.transfer("WD1",500L,PayoutPort.Payee.ofWx(1L,2L),"提现");
        assertTrue(result.accepted());
        assertFalse(result.immediatePaid());
        mockServer.verify();
    }
}
