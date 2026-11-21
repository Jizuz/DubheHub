package com.dubhehub.agentgateway.isolation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * tasks 5.3（红）：外网来源访问 /internal/* 被拒（credential-vault-S8）：
 * IP 白名单 + 内部 token 双校验，任一不过即拒绝。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "internal.access.token=test-internal-token",
                "internal.access.allow-ips=127.0.0.1,::1,10.0.0.0/8",
                "internal.access.trust-forwarded=true"})
class InternalAccessFilterTest {

    @Autowired
    private TestRestTemplate rest;

    private ResponseEntity<String> call(String forwardedFor, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (forwardedFor != null) {
            headers.set("X-Forwarded-For", forwardedFor);
        }
        if (token != null) {
            headers.set("X-Internal-Token", token);
        }
        return rest.exchange("/internal/audit?traceId=nope", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
    }

    @Test
    void externalSourceIsRejectedRegardlessOfToken() {
        assertEquals(HttpStatus.FORBIDDEN,
                call("203.0.113.9", "test-internal-token").getStatusCode(),
                "外网 IP 即使 token 正确也必须 403（IP 维度先拒）");
        assertEquals(HttpStatus.FORBIDDEN,
                call("203.0.113.9", null).getStatusCode(),
                "外网 IP 无 token 必须 403");
    }

    @Test
    void internalSourceWithoutValidTokenIsRejected() {
        assertEquals(HttpStatus.UNAUTHORIZED,
                call("10.1.2.3", null).getStatusCode(),
                "内网 IP 缺 token 必须 401");
        assertEquals(HttpStatus.UNAUTHORIZED,
                call("10.1.2.3", "wrong-token").getStatusCode(),
                "内网 IP token 错误必须 401");
    }

    @Test
    void internalSourceWithTokenIsAllowed() {
        assertEquals(HttpStatus.OK,
                call("10.1.2.3", "test-internal-token").getStatusCode(),
                "内网 IP + 正确 token 必须放行");
    }
}
