package com.wuling.finance.port;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.security.InternalFundsSigner;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RemoteYeepayBalanceAdapterTest {
    private static final String SECRET="funds-unit-test-secret-for-balance-requests";

    @Test @SuppressWarnings("unchecked")
    void originalRequestIsSignedAndOnlyMatchingResponseCanFundAnAccount() {
        var builder=RestClient.builder().baseUrl("http://trade");
        var remote=MockRestServiceServer.bindTo(builder).build();
        var adapter=new RemoteYeepayBalanceAdapter(builder.build());adapter.setCallbackSecret(SECRET);
        var request=new YeepayBalancePort.Request("DV1","P","P","R",123L,null,null,null);
        var json=new ObjectMapper();String path="/internal/yeepay/balance/apply";
        remote.expect(requestTo("http://trade"+path)).andRespond(http->{
            Map<String,Object> body=json.readValue(((MockClientHttpRequest)http).getBodyAsString(StandardCharsets.UTF_8),Map.class);
            assertFalse(body.containsKey("return"));
            var sig=http.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
            assertTrue(InternalFundsSigner.verify(SECRET,path,body,http.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER),sig));
            var result=InternalFundsSigner.signedResponse(SECRET,path,sig,Map.of("status","SUCCESS","channelNo","C1","detailNo","D1","debitFen",123,"creditFen",123,"feeFen",0));
            return withSuccess(json.writeValueAsString(result),MediaType.APPLICATION_JSON).createResponse(http);
        });
        remote.expect(requestTo("http://trade"+path)).andRespond(withSuccess("{\"status\":\"SUCCESS\",\"creditFen\":123}",MediaType.APPLICATION_JSON));
        assertEquals("SUCCESS",adapter.apply(request).status());
        assertEquals("PROCESSING",adapter.apply(request).status());
        remote.verify();
    }
}
