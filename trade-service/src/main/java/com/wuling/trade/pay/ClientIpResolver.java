package com.wuling.trade.pay;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 小程序预支付共用的请求 IP 解析。 */
public final class ClientIpResolver {
    private static final Logger log = LoggerFactory.getLogger(ClientIpResolver.class);

    private ClientIpResolver() { }

    /** 优先级：X-Forwarded-For 首个非内网地址 > X-Real-IP > remoteAddr。 */
    public static String resolve() {
        try {
            HttpServletRequest request = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
            String xff = request.getHeader("X-Forwarded-For");
            String realIp = request.getHeader("X-Real-IP");
            String remoteAddr = request.getRemoteAddr();
            String resolved = null;

            if (xff != null && !xff.isBlank()) {
                for (String part : xff.split(",")) {
                    String ip = part.trim();
                    if (!ip.isEmpty() && !isPrivateIp(ip)) {
                        resolved = ip;
                        break;
                    }
                }
            }
            if (resolved == null && realIp != null && !realIp.isBlank()) {
                resolved = realIp.trim();
            }
            if (resolved == null) {
                resolved = remoteAddr;
            }
            log.info("下单 IP 解析 clientIp={} xff={} realIp={} remoteAddr={}", resolved, xff, realIp, remoteAddr);
            return resolved;
        } catch (Exception e) {
            // 取不到 IP 时保持既有的通道兜底行为。
            return null;
        }
    }

    private static boolean isPrivateIp(String ip) {
        return ip.startsWith("10.") || ip.startsWith("192.168.")
                || ip.startsWith("172.16.") || ip.startsWith("172.17.")
                || ip.startsWith("172.18.") || ip.startsWith("172.19.")
                || ip.startsWith("172.2") || ip.startsWith("172.30.")
                || ip.startsWith("172.31.") || ip.startsWith("127.");
    }
}
