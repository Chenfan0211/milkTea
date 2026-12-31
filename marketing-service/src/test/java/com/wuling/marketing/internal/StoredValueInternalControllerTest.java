package com.wuling.marketing.internal;

import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.security.InternalFundsSigner;
import com.wuling.marketing.service.StoredValueService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StoredValueInternalControllerTest {
    private static final String SECRET="stored-value-test-secret-at-least-32-bytes";

    @Test void authenticatedActionBindsAllFundsFieldsAndReply(){
        var service=mock(StoredValueService.class);
        var controller=new StoredValueInternalController(service);
        ReflectionTestUtils.setField(controller,"callbackSecret",SECRET);
        String action="/internal/stored-value-orders/balance/pay";
        Map<String,Object> body=Map.of("userId",8L,"amount",70L,"bizNo","PAY:O1","attemptEpoch",2L);
        var proof=InternalFundsSigner.sign(SECRET,action,body);
        HttpHeaders headers=headers(proof);
        assertThrows(BusinessException.class,()->controller.payWithBalance(body,new HttpHeaders()));
        assertThrows(BusinessException.class,()->controller.payWithBalance(Map.of("userId",8L,"amount",700L,"bizNo","PAY:O1","attemptEpoch",2L),headers));
        assertThrows(BusinessException.class,()->controller.refundToBalance(body,headers));
        verifyNoInteractions(service);
        var response=controller.payWithBalance(body,headers);
        assertEquals(true,response.get("success"));
        assertTrue(InternalFundsSigner.verifyResponse(SECRET,action,proof.signature(),response));
        verify(service).payWithBalance(8L,70L,"PAY:O1",2L);
    }

    @Test void missingOrderIsSignedButDatabaseFailureIsNotAbsence(){
        var service=mock(StoredValueService.class);
        var controller=new StoredValueInternalController(service);
        ReflectionTestUtils.setField(controller,"callbackSecret",SECRET);
        String action="/internal/stored-value-orders/CZ1";
        var proof=InternalFundsSigner.sign(SECRET,action,Map.of("orderNo","CZ1"));
        when(service.requireByOrderNo("CZ1")).thenThrow(new BusinessException(ResultCode.NOT_FOUND,"missing"));
        var response=controller.findByOrderNo("CZ1",headers(proof));
        assertEquals(false,response.get("found"));
        assertTrue(InternalFundsSigner.verifyResponse(SECRET,action,proof.signature(),response));
        doThrow(new IllegalStateException("db unavailable")).when(service).requireByOrderNo("CZ1");
        assertThrows(IllegalStateException.class,()->controller.findByOrderNo("CZ1",headers(proof)));
    }

    private static HttpHeaders headers(InternalFundsSigner.Proof proof){
        HttpHeaders headers=new HttpHeaders();
        headers.set(InternalFundsSigner.TIMESTAMP_HEADER,proof.timestamp());
        headers.set(InternalFundsSigner.SIGNATURE_HEADER,proof.signature());
        return headers;
    }
}
