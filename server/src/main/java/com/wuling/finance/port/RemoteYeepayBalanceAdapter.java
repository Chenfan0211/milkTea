package com.wuling.finance.port;

import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.client.RestClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

@Component
public class RemoteYeepayBalanceAdapter implements YeepayBalancePort {
    private final RestClient client;
    private final ObjectMapper json=new ObjectMapper();
    private String callbackSecret;

    @Value("${app.pay.callback-secret:}")
    void setCallbackSecret(String secret) { callbackSecret=secret; }

    public RemoteYeepayBalanceAdapter(RestClient client) { this.client = client; }

    @Override public boolean available() { return capability("available"); }

    @Override public boolean returnAvailable() { return capability("returnAvailable"); }

    private boolean capability(String name) {
        try {
            Map<?, ?> result = SignedYeepayFundsClient.post(client,callbackSecret,"/internal/yeepay/balance/available",Map.of());
            return result != null && Boolean.TRUE.equals(result.get(name));
        } catch (Exception e) { return false; }
    }

    @Override public Result apply(Request request) { return call("/internal/yeepay/balance/apply", request); }

    @Override public Result query(Request request) { return call("/internal/yeepay/balance/query", request); }

    private Result call(String path, Request request) {
        try {
            // 明确传输契约，isReturn() 等本地派生属性不得隐式成为外部资金参数。
            Map<String,Object> body=new java.util.LinkedHashMap<>();
            body.put("requestNo",request.requestNo());body.put("parentMerchantNo",request.parentMerchantNo());
            body.put("merchantNo",request.merchantNo());body.put("receiverNo",request.receiverNo());body.put("amountFen",request.amountFen());
            body.put("originalRequestNo",request.originalRequestNo());body.put("originalChannelNo",request.originalChannelNo());body.put("originalDetailNo",request.originalDetailNo());
            Result result = json.convertValue(SignedYeepayFundsClient.post(client,callbackSecret,path,body),Result.class);
            return result == null ? Result.processing("易宝余额分账服务未返回结果") : result;
        } catch (Exception e) {
            return Result.processing("易宝余额分账通信结果未知");
        }
    }
}
