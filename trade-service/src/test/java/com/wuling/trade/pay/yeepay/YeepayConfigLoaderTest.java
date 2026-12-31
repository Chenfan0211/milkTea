package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.security.InternalFundsSigner;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class YeepayConfigLoaderTest {
    private static final String SECRET = "test-only-funds-signing-key-32-bytes";
    private static final String PATH = "/internal/platform/yeepay-config";

    @Test
    void startupRetriesUntilAuthenticatedPlatformConfigArrivesThenFreezesIt() {
        var builder = RestClient.builder().baseUrl("http://server");
        var remote = MockRestServiceServer.bindTo(builder).build();
        var properties = new YeepayProperties();
        properties.setChannel("yeepay");
        properties.setAppKey("legacy-app");
        properties.setMerchantNo("legacy-parent");
        properties.setPlatformMerchantNo("legacy-platform");
        properties.setPrivateKey("legacy-key");
        var loader = new YeepayConfigLoader(properties, builder.build(), SECRET);
        String uri = "http://server" + PATH + "?subjectId=1";

        remote.expect(requestTo(uri)).andRespond(withServerError());
        remote.expect(requestTo(uri)).andRespond(withSuccess("{\"complete\":true}", MediaType.APPLICATION_JSON));
        remote.expect(requestTo(uri)).andRespond(request -> {
            String signature = request.getHeaders().getFirst(InternalFundsSigner.SIGNATURE_HEADER);
            String timestamp = request.getHeaders().getFirst(InternalFundsSigner.TIMESTAMP_HEADER);
            assertThat(InternalFundsSigner.verify(SECRET, PATH, Map.of("subjectId", 1L), timestamp, signature)).isTrue();
            Map<String, Object> body = Map.of("complete", true, "appKey", "test-app",
                    "merchantNo", "test-parent", "platformMerchantNo", "test-platform",
                    "privateKey", "test-private-key", "yopPublicKey", "test-public-key");
            var signed = InternalFundsSigner.signedResponse(SECRET, PATH, signature, body);
            return withSuccess(new ObjectMapper().writeValueAsString(signed), MediaType.APPLICATION_JSON)
                    .createResponse(request);
        });

        loader.awaitPlatformConfiguration();
        assertThat(properties.isEnabled()).isFalse();
        loader.loadOnStartup();
        assertThat(properties.isEnabled()).isFalse();
        loader.loadOnStartup();
        assertThat(properties.isEnabled()).isFalse();
        loader.loadOnStartup();
        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.getPlatformMerchantNo()).isEqualTo("test-platform");
        loader.loadOnStartup();
        remote.verify();
    }
}
