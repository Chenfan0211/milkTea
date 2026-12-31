package com.wuling.finance.payee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.security.InternalFundsSigner;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RemoteYeepaySettleCardAdapterTest {
    @Test void bindingResultWithoutProviderProofCannotBeTreatedAsVerified() {
        String secret="test-funds-secret-32bytes-or-longer";
        String path="/internal/yeepay/settle-card";
        var builder=RestClient.builder().baseUrl("http://trade.test");
        var remote=MockRestServiceServer.bindTo(builder).build();
        Map<String,Object> body=Map.of("merchantNo","SUB","bankCardType","DEBIT_CARD","accountNo","1234567890123456");
        remote.expect(requestTo("http://trade.test"+path)).andRespond(request->{
            String signature=request.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
            assertTrue(InternalFundsSigner.verify(secret,path,body,request.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER),signature));
            var receipt=InternalFundsSigner.signedResponse(secret,path,signature,Map.of("accepted",true,"unknown",true,"settleCardId","","failReason",""));
            return withSuccess(new ObjectMapper().writeValueAsString(receipt),MediaType.APPLICATION_JSON).createResponse(request);
        });
        var adapter=new RemoteYeepaySettleCardAdapter(builder.build(),"yeepay");
        ReflectionTestUtils.setField(adapter,"payoutSecret",secret);
        var result=adapter.bind("SUB","PRIVATE","1234567890123456",null,null);
        assertTrue(result.unknown());
        assertTrue(result.settleCardId()==null || result.settleCardId().isBlank());
        remote.verify();
    }
}
