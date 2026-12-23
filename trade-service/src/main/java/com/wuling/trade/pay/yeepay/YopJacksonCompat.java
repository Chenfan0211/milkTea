package com.wuling.trade.pay.yeepay;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.Version;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.AnnotationIntrospector;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.yeepay.yop.sdk.utils.JsonUtils;
import com.yeepay.yop.sdk.utils.json.KeepAsRawStringDeserializer;

import java.io.IOException;

/**
 * 让易宝 SDK 4.4.15 能在 Jackson 2.17 下读出正常响应。
 *
 * <p><b>为什么必须自己补</b>：{@link KeepAsRawStringDeserializer} 用
 * {@code JsonParser.getCurrentLocation().getSourceRef()} 把原始 JSON 切成字符串，
 * 并且只接受 {@code String} / {@code StringReader}。Spring Boot 3.3 的 Jackson 2.17
 * 从字节流解析时 source 是 {@code byte[]}，成功响应的 {@code result} 是对象或数组，
 * 反序列化直接抛 {@code IllegalArgumentException}。错误信封不走这个字段，所以以前的
 * {@code 40047} 能读出来，正常响应全部失败。官方 SDK 最新仍是 4.4.15，没有修复。
 *
 * <p><b>为什么不只用 BeanDeserializerModifier</b>：Jackson 对字段上的
 * {@code @JsonDeserialize(using=...)} 在构造属性时就定好了，不会再交给
 * {@code modifyDeserializer}。只注册 modifier 换不掉它。因此同时插入
 * {@link AnnotationIntrospector}，在发现这个反序列化器时改成
 * {@link RawJsonAsStringDeserializer}。modifier 仍保留，覆盖 Jackson 若把该类型
 * 当成 Bean 反序列化器的路径。
 */
final class YopJacksonCompat {

    private static final String MODULE_ID = "wuling-yop-jackson-compat";

    private static volatile boolean installed;

    private YopJacksonCompat() {
    }

    /** 幂等。必须在第一次易宝请求（含平台证书下载）之前调用。 */
    static void install() {
        if (installed) {
            return;
        }
        synchronized (YopJacksonCompat.class) {
            if (installed) {
                return;
            }
            ObjectMapper mapper = JsonUtils.getObjectMapper();
            mapper.registerModule(new SimpleModule(MODULE_ID) {
                @Override
                public void setupModule(SetupContext context) {
                    super.setupModule(context);
                    context.addBeanDeserializerModifier(new BeanDeserializerModifier() {
                        @Override
                        public JsonDeserializer<?> modifyDeserializer(DeserializationConfig config,
                                                                       BeanDescription beanDesc,
                                                                       JsonDeserializer<?> deserializer) {
                            if (deserializer instanceof KeepAsRawStringDeserializer) {
                                return new RawJsonAsStringDeserializer();
                            }
                            return deserializer;
                        }
                    });
                    context.insertAnnotationIntrospector(new AnnotationIntrospector() {
                        @Override
                        public Version version() {
                            return Version.unknownVersion();
                        }

                        @Override
                        public Object findDeserializer(Annotated annotated) {
                            com.fasterxml.jackson.databind.annotation.JsonDeserialize ann =
                                    annotated.getAnnotation(
                                            com.fasterxml.jackson.databind.annotation.JsonDeserialize.class);
                            if (ann != null && KeepAsRawStringDeserializer.class.equals(ann.using())) {
                                return RawJsonAsStringDeserializer.class;
                            }
                            return null;
                        }
                    });
                }
            });
            installed = true;
        }
    }

    /**
     * 对象和数组用 {@code readTree} 得到 JSON 文本，不再依赖 source 是字符串。
     * 字符串、数字、布尔、null 与 SDK 原实现一致，避免 {@code setStringResult} 二次解析走样。
     */
    static final class RawJsonAsStringDeserializer extends JsonDeserializer<String> {

        @Override
        public String deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            JsonToken token = parser.currentToken();
            if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                JsonNode node = parser.getCodec().readTree(parser);
                return node == null ? null : node.toString();
            }
            if (token == JsonToken.VALUE_STRING) {
                return "\"" + parser.getText() + "\"";
            }
            return parser.getText();
        }
    }
}
