package com.wuling.system.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.security.InternalFundsSigner;
import com.wuling.common.security.SensitiveCrypto;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class YeepayConfigInternalControllerTest {
    private static final String SECRET = "test-only-funds-signing-key-32-bytes";
    private static final String PATH = "/internal/platform/yeepay-config";

    @Test
    void refusesUnsignedConfigurationRequestsBeforeReadingDatabase() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var controller = new YeepayConfigInternalController(jdbc, new ObjectMapper(), SECRET);
        assertThatThrownBy(() -> controller.yeepayConfig(1L, null, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("403");
        verifyNoInteractions(jdbc);
    }

    @Test
    void signedConfigurationRequiresPlatformMerchantAndReturnsAuthenticatedDecryptedKey() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ObjectMapper json = new ObjectMapper();
        var controller = new YeepayConfigInternalController(jdbc, json, SECRET);
        var proof = InternalFundsSigner.sign(SECRET, PATH, Map.of("subjectId", 1L));
        String query = "select pay_config from platform_profile where subject_id = ? and deleted = 0";
        when(jdbc.queryForList(query, 1L)).thenReturn(List.of(Map.of("pay_config",
                "{\"yeepayAppKey\":\"test-app\",\"yeepayMerchantNo\":\"test-parent\",\"yeepayPrivateKey\":\"test-key\"}")));
        Map<String, Object> missing = controller.yeepayConfig(1L, proof.timestamp(), proof.signature());
        assertThat(missing).containsEntry("complete", false).doesNotContainKey("privateKey");
        assertThat(InternalFundsSigner.verifyResponse(SECRET, PATH, proof.signature(), missing)).isTrue();

        SensitiveCrypto.initialize(Base64.getEncoder().encodeToString(new byte[32]));
        try {
            String encrypted = SensitiveCrypto.encrypt("test-private-key");
            String config = json.writeValueAsString(Map.of("yeepayAppKey", "test-app",
                    "yeepayMerchantNo", "test-parent", "yeepayPlatformMerchantNo", "test-platform",
                    "yeepayPrivateKey", encrypted, "yeepayYopPublicKey", "test-public-key"));
            when(jdbc.queryForList(query, 1L)).thenReturn(List.of(Map.of("pay_config", config)));
            Map<String, Object> response = controller.yeepayConfig(1L, proof.timestamp(), proof.signature());
            assertThat(response).containsEntry("complete", true).containsEntry("privateKey", "test-private-key");
            assertThat(InternalFundsSigner.verifyResponse(SECRET, PATH, proof.signature(), response)).isTrue();
        } finally {
            SensitiveCrypto.initialize(null);
        }
    }
}
