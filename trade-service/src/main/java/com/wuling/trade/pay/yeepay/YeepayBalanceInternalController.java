package com.wuling.trade.pay.yeepay;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.wuling.common.security.InternalFundsSigner;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

@RestController
@RequestMapping("/internal/yeepay/balance")
@ConditionalOnProperty(name = "app.pay.yeepay.channel", havingValue = "yeepay")
public class YeepayBalanceInternalController {
    private final YeepayBalanceDivideService service;
    private final ObjectMapper json;
    private final String secret;

    public YeepayBalanceInternalController(YeepayBalanceDivideService service,ObjectMapper json,@Value("${app.pay.callback-secret:}") String secret) {
        this.service=service;this.json=json;this.secret=secret;
    }

    @PostMapping("/available")
    public Map<String,Object> available(@RequestBody Map<String,Object> body,
                                        @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                        @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        String path="/internal/yeepay/balance/available";authorize(path,body,timestamp,signature);
        return InternalFundsSigner.signedResponse(secret,path,signature,Map.of("available",service.available(),"returnAvailable",true));
    }

    @PostMapping("/apply")
    public Map<String,Object> apply(@RequestBody Map<String,Object> body,
                                    @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                    @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        return handle("/internal/yeepay/balance/apply",body,timestamp,signature,true);
    }

    @PostMapping("/query")
    public Map<String,Object> query(@RequestBody Map<String,Object> body,
                                    @RequestHeader(value=InternalFundsSigner.TIMESTAMP_HEADER,required=false) String timestamp,
                                    @RequestHeader(value=InternalFundsSigner.SIGNATURE_HEADER,required=false) String signature) {
        return handle("/internal/yeepay/balance/query",body,timestamp,signature,false);
    }

    private void authorize(String path,Map<String,Object> body,String timestamp,String signature) {
        if (!InternalFundsSigner.verify(secret,path,body,timestamp,signature)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"余额分账内部请求未核证");
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> handle(String path,Map<String,Object> body,String timestamp,String signature,boolean apply) {
        authorize(path,body,timestamp,signature);
        long amount;
        try { amount=new java.math.BigDecimal(body.get("amountFen").toString()).longValueExact(); }
        catch(RuntimeException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"余额分账金额不合法"); }
        var original=new java.util.LinkedHashMap<>(body);
        original.put("amountFen",amount);
        var request=json.convertValue(original,YeepayBalanceDivideService.Request.class);
        var result=apply?service.apply(request):service.query(request);
        return InternalFundsSigner.signedResponse(secret,path,signature,json.convertValue(result,Map.class));
    }
}
