package com.wuling.common.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** 仅完整卡号可以生成结算方向凭证，掩码不能作为匹配依据。 */
public final class PayoutCardFingerprint {
    private PayoutCardFingerprint() { }
    public static String of(String card, String secret) {
        if (card == null || !card.matches("[0-9]{12,30}")) return null;
        return sign("payout-card:"+card,secret);
    }

    /** 微信账户指纹与小程序 AppID 绑定，避免冻结后修改 openid 或跨应用收款。 */
    public static String ofOpenid(String appId,String openid,String secret) {
        if (appId==null || appId.isBlank() || openid==null || openid.isBlank() || openid.length()>128) return null;
        return sign("payout-wx:"+appId+":"+openid,secret);
    }

    private static String sign(String material,String secret) {
        if (secret == null || secret.length()<32) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(material.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("收款账户凭证生成失败", e);
        }
    }
}
