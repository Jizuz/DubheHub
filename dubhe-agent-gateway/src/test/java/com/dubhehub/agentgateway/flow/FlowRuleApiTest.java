package com.dubhehub.agentgateway.flow;

import com.dubhehub.agentgateway.authz.ConfigStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 5.1（红）：限流/熔断/重试/灰度规则 CRUD 与下发
 * （traffic-S5 配置侧；网关热加载的前提是控制面配置面完整）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
                "internal.access.token="
        })
class FlowRuleApiTest {

    private static final String TEST_KEY_PREFIX = "rl:test-flow-";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ConfigStore configStore;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<Long> createdIds = new java.util.ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long id : createdIds) {
            jdbc.update("DELETE FROM t_flow_rule WHERE id = ?", id);
        }
    }

    private HttpHeaders json() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> createRule(String ruleKey, String ruleType,
                                           String ruleValue) {
        Map<String, Object> body = new HashMap<>();
        body.put("ruleKey", ruleKey);
        body.put("ruleType", ruleType);
        body.put("ruleValue", ruleValue);
        ResponseEntity<Map> resp = rest.postForEntity(
                "/internal/flow/rules", new HttpEntity<>(body, json()),
                Map.class);
        assertEquals(HttpStatus.OK, resp.getStatusCode(),
                "合法规则必须创建成功: " + ruleKey + " -> " + resp.getBody());
        Number id = (Number) resp.getBody().get("id");
        assertNotNull(id, "创建响应必须返回 id");
        createdIds.add(id.longValue());
        return resp.getBody();
    }

    @Test
    @SuppressWarnings("unchecked")
    void ruleCrudPushesConfigVersioned() {
        String key = TEST_KEY_PREFIX + UUID.randomUUID();
        Map<String, Object> created = createRule(key, "ratelimit",
                "{\"qps\":10,\"burst\":20}");
        long version1 = ((Number) created.get("version")).longValue();

        // 下发：flow-rules 配置键收到带版本的快照（traffic-S5 配置侧）
        var pushed = configStore.get("agent-gateway/flow-rules");
        assertTrue(pushed.isPresent(), "规则变更必须推送 flow 配置");
        assertTrue(pushed.get().payload().contains(key),
                "推送内容必须含 ruleKey");
        assertEquals(version1, pushed.get().version(),
                "推送版本必须与变更版本一致");

        // 更新后版本递增、推送更新
        Map<String, Object> update = new HashMap<>();
        update.put("ruleValue", "{\"qps\":20,\"burst\":40}");
        ResponseEntity<Map> putResp = rest.exchange(
                "/internal/flow/rules/" + created.get("id"), HttpMethod.PUT,
                new HttpEntity<>(update, json()), Map.class);
        assertEquals(HttpStatus.OK, putResp.getStatusCode());
        long version2 = ((Number) putResp.getBody().get("version"))
                .longValue();
        assertTrue(version2 > version1, "更新必须递增版本（热加载触发源）");
        assertEquals(version2,
                configStore.get("agent-gateway/flow-rules").get().version());

        // 软删后 listActive 不含、版本再递增
        ResponseEntity<Map> delResp = rest.exchange(
                "/internal/flow/rules/" + created.get("id"),
                HttpMethod.DELETE, null, Map.class);
        assertEquals(HttpStatus.OK, delResp.getStatusCode());
        List<Map<String, Object>> active = rest.getForObject(
                "/internal/flow/rules", List.class);
        assertFalse(active.stream().anyMatch(
                        r -> key.equals(r.get("ruleKey"))),
                "软删后 active 列表不得再含该规则");
        assertTrue(configStore.get("agent-gateway/flow-rules").get()
                        .version() > version2, "删除必须再次触发推送");
    }

    @Test
    void invalidRuleTypeOrBadJsonIsRejected() {
        Map<String, Object> badType = new HashMap<>();
        badType.put("ruleKey", TEST_KEY_PREFIX + UUID.randomUUID());
        badType.put("ruleType", "not-a-type");
        badType.put("ruleValue", "{}");
        ResponseEntity<String> resp1 = rest.postForEntity(
                "/internal/flow/rules", new HttpEntity<>(badType, json()),
                String.class);
        assertEquals(HttpStatus.BAD_REQUEST, resp1.getStatusCode(),
                "非法 rule_type 必须 400 快速失败");

        Map<String, Object> badJson = new HashMap<>();
        badJson.put("ruleKey", TEST_KEY_PREFIX + UUID.randomUUID());
        badJson.put("ruleType", "ratelimit");
        badJson.put("ruleValue", "not-json{");
        ResponseEntity<String> resp2 = rest.postForEntity(
                "/internal/flow/rules", new HttpEntity<>(badJson, json()),
                String.class);
        assertEquals(HttpStatus.BAD_REQUEST, resp2.getStatusCode(),
                "rule_value 非法 JSON 必须 400 快速失败");
    }

    @Test
    void retryRuleForWriteToolMustBeNonRetriable() {
        // traffic-S 重试强管控：高危写 MCP 禁止自动重试
        Map<String, Object> writeRetry = new HashMap<>();
        writeRetry.put("ruleKey", "retry:test-write-"
                + UUID.randomUUID());
        writeRetry.put("ruleType", "retry");
        writeRetry.put("ruleValue",
                "{\"tool\":\"update_record\",\"retriable\":true,"
                        + "\"maxRetries\":2}");
        ResponseEntity<String> resp = rest.postForEntity(
                "/internal/flow/rules", new HttpEntity<>(writeRetry, json()),
                String.class);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(),
                "retriable=true 且工具名属写类名单的规则必须被拒绝");
    }
}
