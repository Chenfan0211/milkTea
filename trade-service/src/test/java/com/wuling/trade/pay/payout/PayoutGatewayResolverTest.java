package com.wuling.trade.pay.payout;

import com.wuling.trade.port.UserQueryPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 出款通道选型与 mock 语义测试。 */
class PayoutGatewayResolverTest {

    @Test
    void resolverSelectsMockByDefault() {
        PayoutGatewayResolver resolver = new PayoutGatewayResolver(
                List.of(new MockPayoutGateway()), "mock");

        assertEquals("MOCK", resolver.activeChannel());
        assertTrue(resolver.isMockChannel());
        assertTrue(resolver.active().isImmediate(), "mock 通道应即时到账");
    }

    @Test
    void resolverFailsFastOnUnknownChannel() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                new PayoutGatewayResolver(List.of(new MockPayoutGateway()), "wxpay"));
    }

    @Test
    void mockTransferAcceptsImmediately() {
        PayoutGateway gateway = new MockPayoutGateway();
        PayoutGateway.PayoutResult result = gateway.transfer("WD1", 100L,
                PayoutGateway.PayeeRef.ofWx(1L, "openid1"), "测试");

        assertTrue(result.accepted());
        assertNotNull(result.batchNo());
    }

    @Test
    void payoutServiceQueriesOpenidBeforeTransfer() {
        UserQueryPort userQueryPort = mock(UserQueryPort.class);
        PayoutGatewayResolver resolver = new PayoutGatewayResolver(List.of(new MockPayoutGateway()), "mock");
        PayoutService service = new PayoutService(resolver, userQueryPort);

        // openid 缺失 → fail-closed
        when(userQueryPort.findOpenid(any())).thenReturn(null);
        PayoutGateway.PayoutResult noOpenid = service.applyWx("WD1", 100L, 1L, "测试");
        assertFalse(noOpenid.accepted(), "openid 缺失必须拒绝，不能静默成功");

        // openid 正常 → 受理成功
        when(userQueryPort.findOpenid(any())).thenReturn("openid-1");
        PayoutGateway.PayoutResult ok = service.applyWx("WD2", 100L, 1L, "测试");
        assertTrue(ok.accepted());
    }

    @Test
    void wxReceivesOnlyTheOpenidFrozenAtApplication() {
        UserQueryPort users=mock(UserQueryPort.class);
        PayoutGateway wx=mock(PayoutGateway.class);
        when(wx.channel()).thenReturn("WXPAY");
        when(wx.supportsNewPayout()).thenReturn(true);
        var service=new PayoutService(new PayoutGatewayResolver(List.of(new MockPayoutGateway(),wx),"wxpay"),users);
        String secret="test-secret-with-at-least-thirty-two-characters";
        org.springframework.test.util.ReflectionTestUtils.setField(service,"payoutProofSecret",secret);
        String fingerprint=com.wuling.common.security.PayoutCardFingerprint.ofOpenid("APP","ORIGINAL",secret);
        when(users.findOpenid(1L)).thenReturn("REPLACED");
        assertFalse(service.applyWx("WD",500L,1L,"提现","WXPAY","M",fingerprint,"APP").accepted());
        verify(wx,never()).transfer(anyString(),anyLong(),any(),anyString());
        when(users.findOpenid(1L)).thenReturn("ORIGINAL");
        when(wx.transfer(anyString(),anyLong(),any(),anyString())).thenReturn(new PayoutGateway.PayoutResult(true,"R",null));
        assertTrue(service.applyWx("WD",500L,1L,"提现","WXPAY","M",fingerprint,"APP").accepted());
        verify(wx).transfer(eq("WD"),eq(500L),argThat(payee->"ORIGINAL".equals(payee.wxOpenid())&&"APP".equals(payee.wxAppId())),eq("提现"));
    }

    @Test
    void payoutWithOriginalChannelSurvivesActiveChannelChange() {
        PayoutGateway yeepay = mock(PayoutGateway.class);
        when(yeepay.channel()).thenReturn("YEEPAY");
        when(yeepay.supportsNewPayout()).thenReturn(true);
        PayoutGateway wx=mock(PayoutGateway.class);
        when(wx.channel()).thenReturn("WXPAY");
        when(wx.supportsNewPayout()).thenReturn(true);
        when(yeepay.transfer(any(), org.mockito.ArgumentMatchers.anyLong(), any(), any()))
                .thenReturn(new PayoutGateway.PayoutResult(true, "YP-RECEIPT", null));
        PayoutGatewayResolver resolver = new PayoutGatewayResolver(
                List.of(new MockPayoutGateway(), yeepay,wx), "wxpay");
        PayoutService service = new PayoutService(resolver, mock(UserQueryPort.class));

        PayoutGateway.PayoutResult result = service.apply("WD", 500L,
                PayoutGateway.PayeeRef.ofYeepay(1L, "sub", "card"), "提现");

        assertEquals("YP-RECEIPT", result.batchNo());
    }

    @Test
    void controllerReportsOriginalChannelAsAsynchronousAndQueriesSameGateway() {
        PayoutGateway yeepay = mock(PayoutGateway.class);
        when(yeepay.channel()).thenReturn("YEEPAY");
        when(yeepay.supportsNewPayout()).thenReturn(true);
        when(yeepay.transfer(any(), org.mockito.ArgumentMatchers.anyLong(), any(), any()))
                .thenReturn(new PayoutGateway.PayoutResult(true, "YP-RECEIPT", null));
        when(yeepay.query("WD", "SUB")).thenReturn(new PayoutGateway.PayoutQueryResult("SUCCESS", null, 500L));
        var resolver = new PayoutGatewayResolver(List.of(new MockPayoutGateway(), yeepay), "yeepay");
        var controller = new PayoutController(new PayoutService(resolver, mock(UserQueryPort.class)));
        String secret="test-funds-secret-32bytes-or-longer";
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"payoutSecret",secret);
        Map<String,Object> applyBody=Map.of("withdrawNo", "WD", "amountFen", 500L,
                "channel", "YEEPAY", "subjectId", 1L, "yeepayMerchantNo", "SUB", "settleCardId", "CARD");
        var applyProof=com.wuling.common.security.InternalFundsSigner.sign(secret,"/internal/payout/apply",applyBody);
        Map<String, Object> applied = controller.apply(applyBody,applyProof.timestamp(),applyProof.signature());
        assertTrue(com.wuling.common.security.InternalFundsSigner.verifyResponse(secret,"/internal/payout/apply",applyProof.signature(),applied));
        assertEquals(true, applied.get("accepted"));
        assertEquals(false, applied.get("immediatePaid"));
        assertEquals("YP-RECEIPT", applied.get("batchNo"));
        Map<String,Object> queryBody=Map.of("withdrawNo", "WD", "channel", "YEEPAY", "yeepayMerchantNo", "SUB");
        var queryProof=com.wuling.common.security.InternalFundsSigner.sign(secret,"/internal/payout/query",queryBody);
        var queried = controller.query(queryBody,queryProof.timestamp(),queryProof.signature());
        assertTrue(com.wuling.common.security.InternalFundsSigner.verifyResponse(secret,"/internal/payout/query",queryProof.signature(),queried));
        assertEquals("SUCCESS", queried.get("status"));
        assertEquals(500L, queried.get("amountFen"));
    }

    @Test void unsignedOrTamperedInternalPayoutCannotDispatch() {
        var service=mock(PayoutService.class);
        var controller=new PayoutController(service);
        String secret="test-funds-secret-32bytes-or-longer";
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"payoutSecret",secret);
        Map<String,Object> body=Map.of("withdrawNo","WD","channel","WXPAY","amountFen",500L);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->controller.apply(body,null,null));
        var proof=com.wuling.common.security.InternalFundsSigner.sign(secret,"/internal/payout/apply",body);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->controller.apply(Map.of("withdrawNo","WD","channel","WXPAY","amountFen",1000L),proof.timestamp(),proof.signature()));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->controller.query(body,proof.timestamp(),proof.signature()));
        verifyNoInteractions(service);
    }

    @Test void mockAndRealMisconfigurationDisablesNewPayoutButPreservesOriginalQuery() {
        PayoutGateway real=mock(PayoutGateway.class);
        when(real.channel()).thenReturn("YEEPAY");
        when(real.supportsNewPayout()).thenReturn(true);
        when(real.query("WD","SUB")).thenReturn(new PayoutGateway.PayoutQueryResult("SUCCESS",null,500L));
        var resolver=new PayoutGatewayResolver(List.of(real,new MockPayoutGateway()),"mock");
        var service=new PayoutService(resolver,mock(UserQueryPort.class));
        assertTrue(service.availableChannels().isEmpty());
        assertFalse(service.apply("MOCK1",100L,new PayoutGateway.PayeeRef(1L,"MOCK",null,null,null),"提现").accepted());
        assertFalse(service.apply("WD",500L,PayoutGateway.PayeeRef.ofYeepay(1L,"SUB","CARD"),"提现").accepted());
        verify(real,never()).transfer(anyString(),anyLong(),any(),anyString());
        assertEquals("SUCCESS",service.query("WD","SUB","YEEPAY").status());
    }

    @Test
    void payoutResolverFallsBackToPayChannelWhenPayoutChannelUnset() {
        // 兼容旧部署：未配 payout-channel 时仍用 app.pay.channel
        PayoutGatewayResolver resolver = new PayoutGatewayResolver(
                List.of(new MockPayoutGateway()), "mock");
        assertEquals("MOCK", resolver.activeChannel());
    }
}
