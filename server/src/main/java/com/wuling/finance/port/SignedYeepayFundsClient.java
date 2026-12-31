package com.wuling.finance.port;

import com.wuling.common.security.InternalFundsSigner;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.Map;

/** 易宝内部资金接口统一认证请求及返回原始凭证的完整正文。 */
public final class SignedYeepayFundsClient {
    private SignedYeepayFundsClient() { }

    @SuppressWarnings("unchecked")
    public static Map<String,Object> post(RestClient client,String secret,String path,Map<String,?> body) {
        var proof=InternalFundsSigner.sign(secret,path,body);
        Map<String,Object> response=client.post().uri(path)
                .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature())
                .body(body).retrieve().body(Map.class);
        if (!InternalFundsSigner.verifyResponse(secret,path,proof.signature(),response)) {
            throw new IllegalStateException("易宝内部资金响应凭证未通过认证");
        }
        var verified=new LinkedHashMap<>(response);
        verified.remove(InternalFundsSigner.RESPONSE_TIMESTAMP);
        verified.remove(InternalFundsSigner.RESPONSE_SIGNATURE);
        return verified;
    }
}
