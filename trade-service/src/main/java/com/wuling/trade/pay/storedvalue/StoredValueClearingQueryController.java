package com.wuling.trade.pay.storedvalue;

import com.wuling.trade.pay.yeepay.YeepayPaymentGateway;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.security.InternalFundsSigner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class StoredValueClearingQueryController {
    private final YeepayPaymentGateway gateway;
    private static final String ACTION="/internal/yeepay/stored-value/clearing/query";
    @Value("${app.pay.callback-secret:}") private String callbackSecret;

    public StoredValueClearingQueryController(YeepayPaymentGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping(ACTION)
    public Map<String,Object> query(@RequestBody Map<String,Object> body,@RequestHeader HttpHeaders headers) {
        String signature=headers.getFirst(InternalFundsSigner.SIGNATURE_HEADER);
        if(!InternalFundsSigner.verify(callbackSecret,ACTION,body,headers.getFirst(InternalFundsSigner.TIMESTAMP_HEADER),signature)){
            throw new BusinessException(ResultCode.FORBIDDEN,"储值清算请求认证失败");
        }
        if (!(body.get("amount") instanceof Number amount)) return InternalFundsSigner.signedResponse(callbackSecret,ACTION,signature,Map.of("confirmed", false));
        Long available = gateway.queryStoredValueClearing((String)body.get("orderNo"), (String)body.get("transactionId"),
                (String)body.get("merchantNo"), amount.longValue());
        return InternalFundsSigner.signedResponse(callbackSecret,ACTION,signature,
                available == null ? Map.of("confirmed", false) : Map.of("confirmed", true, "availableAmount", available));
    }
}
