package com.wuling.trade.pay.yeepay;

import com.yeepay.yop.sdk.model.YopRequestConfig;
import com.yeepay.yop.sdk.service.common.YopClient;
import com.yeepay.yop.sdk.service.common.request.YopRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class YeepayEnvironmentTest {

    @Test
    void sandboxRequestsAlwaysUseSandboxAndConfiguredTimeout() {
        YeepayProperties properties = new YeepayProperties();
        properties.setSandbox(true);
        properties.setHttpTimeoutMs(3700);
        YopClient sdk = mock(YopClient.class);
        YeepayApiClient client = new YeepayApiClient(sdk, properties, false);

        client.get("/rest/test", Map.of());
        client.post("/rest/test", Map.of());
        client.postJson("/rest/test", "{}");

        ArgumentCaptor<YopRequest> requests = ArgumentCaptor.forClass(YopRequest.class);
        verify(sdk, times(3)).request(requests.capture());
        for (YopRequest request : requests.getAllValues()) {
            YopRequestConfig config = request.getRequestConfig();
            assertThat(config.getServerRoot()).isEqualTo("https://sandbox.yeepay.com/yop-center");
            assertThat(config.getConnectTimeout()).isEqualTo(3700);
            assertThat(config.getReadTimeout()).isEqualTo(3700);
            assertThat(config.getSkipVerifySign()).isNotEqualTo(true);
        }
    }

    @Test
    void productionRequestsUseProductionAndRejectDisabledVerification() {
        YeepayProperties properties = new YeepayProperties();
        YopClient sdk = mock(YopClient.class);
        assertThatThrownBy(() -> new YeepayApiClient(sdk, properties, true))
                .hasMessageContaining("验签");

        new YeepayApiClient(sdk, properties, false).get("/rest/test", Map.of());
        ArgumentCaptor<YopRequest> request = ArgumentCaptor.forClass(YopRequest.class);
        verify(sdk).request(request.capture());
        assertThat(request.getValue().getRequestConfig().getServerRoot())
                .isEqualTo("https://openapi.yeepay.com/yop-center");
    }

    @Test
    void sandboxWithoutPublicKeyStopsBeforeSdkInitialization() {
        YeepayProperties properties = new YeepayProperties();
        properties.setSandbox(true);
        YeepaySdkConfig.LazyYopClient client = new YeepaySdkConfig.LazyYopClient(properties);

        assertThatThrownBy(() -> client.request(new YopRequest("/rest/test", "GET")))
                .hasMessageContaining("沙箱平台公钥");
    }

    @Test
    void sandboxCannotUseDefaultProductionCallbackDomain() {
        YeepayProperties properties = new YeepayProperties();
        properties.setChannel("yeepay");
        properties.setSandbox(true);
        assertThatThrownBy(properties::validateOnStartup)
                .hasMessageContaining("YEEPAY_NOTIFY_BASE_URL");
        properties.setNotifyBaseUrl("https://test-notify.example.com");
        properties.validateOnStartup();
    }
}
