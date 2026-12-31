package com.wuling.trade.pay.storedvalue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.security.InternalFundsSigner;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RemoteStoredValueFundsContractTest {
    private static final String SECRET="stored-value-test-secret-at-least-32-bytes";

    @Test @SuppressWarnings("unchecked")
    void remoteBalanceRequiresSignedAndBoundResponse(){
        RestClient.Builder builder=RestClient.builder().baseUrl("http://localhost");
        var server=MockRestServiceServer.bindTo(builder).build();
        var adapter=new RemoteStoredValueBalanceAdapter(builder.build());
        ReflectionTestUtils.setField(adapter,"callbackSecret",SECRET);
        String action="/internal/stored-value-orders/balance/pay";
        server.expect(requestTo("http://localhost"+action)).andRespond(request->{
            var signature=request.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
            var json=new ObjectMapper();
            Map<String,Object> payload=json.readValue(((MockClientHttpRequest)request).getBodyAsString(),Map.class);
            assertEquals(3,payload.get("attemptEpoch"));
            assertTrue(InternalFundsSigner.verify(SECRET,action,payload,request.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER),signature));
            var response=InternalFundsSigner.signedResponse(SECRET,action,signature,Map.of("success",true));
            return withSuccess(json.writeValueAsString(response),MediaType.APPLICATION_JSON).createResponse(request);
        });
        assertDoesNotThrow(()->adapter.deductVersioned(1L,40,"PAY:O1",null,3));
        server.verify(); server.reset();
        server.expect(requestTo("http://localhost"+action)).andRespond(withSuccess("{\"success\":true}",MediaType.APPLICATION_JSON));
        assertThrows(BusinessException.class,()->adapter.deductVersioned(1L,40,"PAY:O1",null,3));
        server.verify();
    }
}
