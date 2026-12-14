package com.dubhehub.agentgateway.isolation;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * 控制面内网隔离（tasks 5.4，credential-vault-S8）：
 * /internal/* 仅限内网访问——IP 白名单 + 内部 token 双校验；
 * 默认 loopback 放行、token 未配置时不启用 token 校验（开发模式）。
 */
@Component
@Order(1)
public class InternalAccessFilter extends OncePerRequestFilter {

    private static final Logger log =
            LoggerFactory.getLogger(InternalAccessFilter.class);

    private final String token;
    private final List<String> allowIps;
    private final boolean trustForwarded;

    public InternalAccessFilter(
            @Value("${internal.access.token:}") String token,
            @Value("${internal.access.allow-ips:127.0.0.1,::1}")
                    String allowIps,
            @Value("${internal.access.trust-forwarded:false}")
                    boolean trustForwarded) {
        this.token = token == null ? "" : token.trim();
        this.allowIps = token == null ? List.of()
                : Arrays.stream(allowIps.split(","))
                        .map(String::trim).filter(s -> !s.isEmpty())
                        .toList();
        this.trustForwarded = trustForwarded;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain)
            throws ServletException, IOException {
        String clientIp = resolveClientIp(request);
        if (!isAllowed(clientIp)) {
            log.warn("internal access denied by ip: ip={}, uri={}",
                    clientIp, request.getRequestURI());
            reject(response, HttpServletResponse.SC_FORBIDDEN,
                    "forbidden: internal network only");
            return;
        }
        if (!token.isEmpty()) {
            String provided = request.getHeader("X-Internal-Token");
            if (!token.equals(provided)) {
                log.warn("internal access denied by token: ip={}, uri={}",
                        clientIp, request.getRequestURI());
                reject(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "unauthorized: internal token required");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private String resolveClientIp(HttpServletRequest request) {
        if (trustForwarded) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                return xff.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }

    private boolean isAllowed(String clientIp) {
        for (String entry : allowIps) {
            if (matches(clientIp, entry)) {
                return true;
            }
        }
        return false;
    }

    /** 支持 IPv4 精确 / IPv4 CIDR（如 10.0.0.0/8）/ IPv6 精确（::1）。 */
    private boolean matches(String clientIp, String entry) {
        if (clientIp.equals(entry)) {
            return true;
        }
        int slash = entry.indexOf('/');
        if (slash < 0) {
            return false;
        }
        try {
            byte[] client = InetAddress.getByName(clientIp).getAddress();
            byte[] base = InetAddress.getByName(
                    entry.substring(0, slash)).getAddress();
            int prefix = Integer.parseInt(entry.substring(slash + 1));
            if (client.length != base.length) {
                return false;
            }
            int fullBytes = prefix / 8;
            int remBits = prefix % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (client[i] != base[i]) {
                    return false;
                }
            }
            if (remBits > 0 && fullBytes < client.length) {
                int mask = 0xFF << (8 - remBits);
                if ((client[fullBytes] & mask) != (base[fullBytes] & mask)) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException | NumberFormatException ex) {
            log.warn("白名单条目无法解析: {} ({})", entry, ex.getMessage());
            return false;
        }
    }

    private void reject(HttpServletResponse response, int status,
                        String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                "{\"ok\":false,\"error\":\"" + message + "\"}");
    }
}
