package com.wuling.trade.port;

import com.wuling.common.security.InternalFundsSigner;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** 内部资金调用的端到端请求和响应认证。 */
public final class SignedFundsClient {
    private SignedFundsClient() { }

    @SuppressWarnings("unchecked")
    public static Map<String,Object> post(RestClient client,String secret,String path,Map<String,?> payload){
        var proof=InternalFundsSigner.sign(secret,path,payload);
        Map<String,Object> response=client.post().uri(path)
                .header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature())
                .body(payload).retrieve().body(Map.class);
        verify(secret,path,proof,response);
        return response;
    }

    @SuppressWarnings("unchecked")
    public static Map<String,Object> get(RestClient client,String secret,String path,Map<String,?> payload,boolean query){
        var proof=InternalFundsSigner.sign(secret,path,payload);
        Map<String,Object> response=client.get().uri(uri->{
                    var builder=uri.path(path);
                    if(query)payload.forEach(builder::queryParam);
                    return builder.build();
                }).header(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp())
                .header(InternalFundsSigner.SIGNATURE_HEADER,proof.signature()).retrieve().body(Map.class);
        verify(secret,path,proof,response);
        return response;
    }

    private static void verify(String secret,String path,InternalFundsSigner.Proof proof,Map<String,Object> response){
        if(!InternalFundsSigner.verifyResponse(secret,path,proof.signature(),response)){
            throw new IllegalStateException("内部资金响应凭证未通过认证");
        }
    }
}
