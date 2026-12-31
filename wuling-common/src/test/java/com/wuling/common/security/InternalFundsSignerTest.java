package com.wuling.common.security;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class InternalFundsSignerTest {
    private static final String SECRET="funds-test-secret-at-least-32-characters";

    @Test void authenticatesFullBodyAndBindsResponseToOriginalRequest() {
        String path="/internal/payout/apply";
        Map<String,Object> request=new LinkedHashMap<>();request.put("withdrawNo","WD1");request.put("amountFen",500L);
        var proof=InternalFundsSigner.sign(SECRET,path,request);
        assertTrue(InternalFundsSigner.verify(SECRET,path,Map.of("amountFen",500,"withdrawNo","WD1"),proof.timestamp(),proof.signature()));
        assertFalse(InternalFundsSigner.verify(SECRET,path,Map.of("amountFen",501,"withdrawNo","WD1"),proof.timestamp(),proof.signature()));
        assertFalse(InternalFundsSigner.verify(SECRET,"/internal/payout/query",request,proof.timestamp(),proof.signature()));
        assertFalse(InternalFundsSigner.verify(SECRET,path,request,Long.toString(Long.MIN_VALUE),proof.signature()));
        assertFalse(InternalFundsSigner.verify("",path,request,proof.timestamp(),proof.signature()));
        var response=InternalFundsSigner.signedResponse(SECRET,path,proof.signature(),Map.of("accepted",true,"withdrawNo","WD1"));
        assertTrue(InternalFundsSigner.verifyResponse(SECRET,path,proof.signature(),response));
        assertFalse(InternalFundsSigner.verifyResponse(SECRET,path,"other",response));
        response.put("accepted",false);
        assertFalse(InternalFundsSigner.verifyResponse(SECRET,path,proof.signature(),response));
    }
}
