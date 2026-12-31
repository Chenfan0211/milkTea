package com.wuling.trade.pay.yeepay;

import com.wuling.common.security.InternalFundsSigner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Map;

@RestController
@ConditionalOnProperty(name="app.pay.yeepay.channel",havingValue="yeepay")
public class YeepayOrderClearingQueryController {
    private static final String PATH="/internal/yeepay/order/clearing/query";
    private final YeepayPaymentGateway gateway;
    private final String secret;

    public YeepayOrderClearingQueryController(YeepayPaymentGateway gateway,@Value("${app.pay.callback-secret:}") String secret) {
        this.gateway=gateway;this.secret=secret;
    }

    @PostMapping(PATH)
    public Map<String,Object> query(@RequestBody Map<String,Object> body,
                                    @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                    @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        if (!InternalFundsSigner.verify(secret,PATH,body,timestamp,signature)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"资金请求未通过认证");
        Map<String,Object> result=Map.of("confirmed",false);
        try {
            String order=(String)body.get("orderNo"),transaction=(String)body.get("transactionId"),merchant=(String)body.get("merchantNo");
            long amount=new BigDecimal(body.get("amount").toString()).longValueExact();
            Long available=gateway.queryDirectOrderClearing(order,transaction,merchant,amount);
            if (available!=null) result=Map.of("confirmed",true,"orderNo",order,"transactionId",transaction,"merchantNo",merchant,"amount",amount,"availableAmount",available);
        } catch (RuntimeException ignored) { }
        return InternalFundsSigner.signedResponse(secret,PATH,signature,result);
    }
}
