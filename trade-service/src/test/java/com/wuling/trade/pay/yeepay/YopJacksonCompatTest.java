package com.wuling.trade.pay.yeepay;

import com.yeepay.yop.sdk.service.common.response.YopResponse;
import com.yeepay.yop.sdk.utils.JsonUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Jackson 2.17 从字节流解析易宝响应时，SDK 自带的反序列化器会失败。
 * 这里用 {@code byte[]} 模拟线上 HttpClient 的读取方式。
 */
class YopJacksonCompatTest {

    @BeforeAll
    static void install() {
        YopJacksonCompat.install();
        YopJacksonCompat.install();
    }

    @Test
    @DisplayName("result 为对象时能读出业务字段")
    void readsObjectResultFromBytes() throws Exception {
        byte[] body = """
                {"result":{"code":"000000","settlableAmount":"1.00"}}
                """.getBytes(StandardCharsets.UTF_8);

        YopResponse response = JsonUtils.getObjectMapper().readValue(body, YopResponse.class);

        assertInstanceOf(Map.class, response.getResult());
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) response.getResult();
        assertEquals("000000", result.get("code"));
        assertEquals("1.00", result.get("settlableAmount"));
    }

    @Test
    @DisplayName("result 为数组时保持数组")
    void readsArrayResultFromBytes() throws Exception {
        byte[] body = """
                {"result":["a",1]}
                """.getBytes(StandardCharsets.UTF_8);

        YopResponse response = JsonUtils.getObjectMapper().readValue(body, YopResponse.class);

        assertInstanceOf(List.class, response.getResult());
        @SuppressWarnings("unchecked")
        List<Object> result = (List<Object>) response.getResult();
        assertEquals(List.of("a", 1), result);
    }

    @Test
    @DisplayName("result 为字符串时保持字符串")
    void readsStringResultFromBytes() throws Exception {
        byte[] body = """
                {"result":"hello"}
                """.getBytes(StandardCharsets.UTF_8);

        YopResponse response = JsonUtils.getObjectMapper().readValue(body, YopResponse.class);

        assertEquals("hello", response.getResult());
    }
}
