package com.wuling.common.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.LinkedHashMap;
import java.util.Map;

/** 内部资金请求与结果的完整正文认证。动作域和请求签名绑定响应，避免串单、串动作。 */
public final class InternalFundsSigner {
    public static final String TIMESTAMP_HEADER="X-Funds-Timestamp";
    public static final String SIGNATURE_HEADER="X-Funds-Signature";
    public static final String RESPONSE_TIMESTAMP="fundsResponseTimestamp";
    public static final String RESPONSE_SIGNATURE="fundsResponseSignature";
    private static final String PREFIX="internal-funds-v1:";
    private static final ObjectMapper JSON=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private InternalFundsSigner() { }

    public record Proof(String timestamp,String signature) { }

    public static Proof sign(String secret,String action,Map<String,?> body) {
        long timestamp=System.currentTimeMillis();
        return new Proof(Long.toString(timestamp),PaymentCallbackSigner.of(secret).sign(PREFIX+action,canonical(body),timestamp));
    }

    public static boolean verify(String secret,String action,Map<String,?> body,String timestamp,String signature) {
        if (timestamp==null || signature==null || action==null || body==null) return false;
        try {
            long now=System.currentTimeMillis();
            long sent=Long.parseLong(timestamp);
            if (sent<now-PaymentCallbackSigner.DEFAULT_TOLERANCE_MS || sent>now+PaymentCallbackSigner.DEFAULT_TOLERANCE_MS) return false;
            return PaymentCallbackSigner.of(secret).verify(PREFIX+action,canonical(body),sent,signature,now);
        } catch (RuntimeException e) { return false; }
    }

    public static Map<String,Object> signedResponse(String secret,String action,String requestSignature,Map<String,?> body) {
        Map<String,Object> response=new LinkedHashMap<>(body);
        Proof proof=sign(secret,responseAction(action,requestSignature),response);
        response.put(RESPONSE_TIMESTAMP,proof.timestamp());
        response.put(RESPONSE_SIGNATURE,proof.signature());
        return response;
    }

    public static boolean verifyResponse(String secret,String action,String requestSignature,Map<String,?> response) {
        if (response==null || action==null || requestSignature==null) return false;
        Map<String,Object> body=new LinkedHashMap<>(response);
        Object timestamp=body.remove(RESPONSE_TIMESTAMP);
        Object signature=body.remove(RESPONSE_SIGNATURE);
        return timestamp instanceof String ts && signature instanceof String sig
                && verify(secret,responseAction(action,requestSignature),body,ts,sig);
    }

    private static String responseAction(String action,String requestSignature) {
        return action+":response:"+requestSignature;
    }

    private static String canonical(Map<String,?> body) {
        try { return JSON.writeValueAsString(body); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalArgumentException("资金请求或结果无法规范化",e); }
    }
}
