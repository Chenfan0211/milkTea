package com.wuling.promotion;

import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static com.wuling.promotion.PromotionIdentityService.first;
import static com.wuling.promotion.PromotionIdentityService.map;

@Service
public class PromotionQrService {
    private static final String LANDING_PAGE="pages/launch/launch";
    private final PromotionIdentityService identities;
    private final JdbcTemplate jdbc;
    private final RestClient wxClient;
    private final String appId;
    private final String appSecret;
    private final String envVersion;
    private String token;
    private Instant expires=Instant.EPOCH;

    public PromotionQrService(PromotionIdentityService identities,JdbcTemplate jdbc,
                              @Value("${app.wx.app-id:}") String appId,
                              @Value("${app.wx.app-secret:}") String appSecret,
                              @Value("${app.promotion.qrcode-env-version:release}") String envVersion) {
        this.identities=identities;
        this.jdbc=jdbc;
        this.appId=appId;
        this.appSecret=appSecret;
        this.envVersion=envVersion;
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(8000);
        this.wxClient=RestClient.builder().requestFactory(factory).baseUrl("https://api.weixin.qq.com").build();
    }

    public Map<String,Object> qrcode(long userId) {
        String code=(String)identities.profile(userId).get("inviteCode");
        String path="/"+LANDING_PAGE+"?inviteCode="+code;
        String cached=first(jdbc.queryForList("SELECT image_base64 FROM promotion_qrcode WHERE user_id=?",String.class,userId));
        if(cached!=null) return map("inviteCode",code,"path",path,"imageBase64",cached);
        if(appId.isBlank()||appSecret.isBlank()) {
            // A local/dev installation can still share the genuine path and invitation code.
            return map("inviteCode",code,"path",path,"imageBase64",null);
        }
        String image;
        try {
            byte[] png=wxClient.post().uri(uri -> uri.path("/wxa/getwxacodeunlimit").queryParam("access_token",accessToken()).build())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("scene",code,"page",LANDING_PAGE,"check_path",false,"env_version",envVersion,"width",430))
                    .retrieve().body(byte[].class);
            // WeChat returns a JSON business error with HTTP 200; never cache it as an image.
            if(png==null||png.length<4 || (png[0]&255)!=0x89 || png[1]!='P' || png[2]!='N' || png[3]!='G') {
                invalidateToken();
                throw new IllegalStateException("微信小程序码响应无有效PNG");
            }
            image=Base64.getEncoder().encodeToString(png);
        } catch(Exception e) {
            // The third-party exception can contain access-token URLs and must not be returned or logged.
            throw new BusinessException(ResultCode.ERROR,"微信小程序码暂不可用，请使用邀请码或稍后重试");
        }
        jdbc.update("INSERT INTO promotion_qrcode(user_id,image_base64) VALUES(?,?) "
                + "ON DUPLICATE KEY UPDATE image_base64=VALUES(image_base64)",userId,image);
        return map("inviteCode",code,"path",path,"imageBase64",image);
    }

    private synchronized String accessToken() {
        if(token!=null && Instant.now().isBefore(expires)) return token;
        Map result=wxClient.post().uri("/cgi-bin/stable_token").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("grant_type","client_credential","appid",appId,"secret",appSecret,"force_refresh",false))
                .retrieve().body(Map.class);
        if(result==null || !(result.get("access_token") instanceof String value) || value.isBlank())
            throw new IllegalStateException("获取小程序码凭证失败");
        long seconds=result.get("expires_in") instanceof Number number?number.longValue():7200;
        token=value;
        expires=Instant.now().plusSeconds(Math.max(0,seconds-120));
        return token;
    }

    private synchronized void invalidateToken() {
        token=null;
        expires=Instant.EPOCH;
    }
}
