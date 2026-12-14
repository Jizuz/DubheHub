package com.dubhehub.agentgateway.flow;

import com.dubhehub.agentgateway.authz.PolicyVersionService;
import com.dubhehub.agentgateway.flow.entity.FlowRuleEntity;
import com.dubhehub.agentgateway.mapper.FlowRuleMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 流量策略管理（tasks 5.2）：限流/熔断/重试/降级/灰度规则 CRUD；
 * 变更递增配置版本并发布 FlowRuleChangedEvent（网关热加载触发源）。
 */
@Service
public class FlowRuleAdminService {

    private static final Logger log =
            LoggerFactory.getLogger(FlowRuleAdminService.class);

    private static final Set<String> RULE_TYPES = Set.of(
            "ratelimit", "circuitbreaker", "retry", "degrade", "gray");

    /** 高危写类工具名关键词（traffic-S：写类禁止自动重试）。 */
    private static final List<String> WRITE_TOOL_MARKERS = List.of(
            "update", "insert", "create", "delete", "write", "submit",
            "commit", "revoke", "grant");

    private final FlowRuleMapper ruleMapper;
    private final PolicyVersionService versionService;
    private final ApplicationEventPublisher publisher;
    private final ObjectMapper objectMapper;

    public FlowRuleAdminService(FlowRuleMapper ruleMapper,
                                PolicyVersionService versionService,
                                ApplicationEventPublisher publisher,
                                ObjectMapper objectMapper) {
        this.ruleMapper = ruleMapper;
        this.versionService = versionService;
        this.publisher = publisher;
        this.objectMapper = objectMapper;
    }

    public long createRule(FlowRuleEntity entity) {
        validate(entity);
        ruleMapper.insert(entity);
        return bumpAndPublish(entity.getRuleKey());
    }

    public long updateRule(long id, FlowRuleEntity patch) {
        FlowRuleEntity current = ruleMapper.selectById(id);
        if (current == null || current.getStatus() == null
                || current.getStatus() != 1) {
            throw new IllegalArgumentException("规则不存在或已删除: " + id);
        }
        // 部分更新：仅覆盖显式传入的字段
        if (patch.getRuleKey() != null) {
            current.setRuleKey(patch.getRuleKey());
        }
        if (patch.getRuleType() != null) {
            current.setRuleType(patch.getRuleType());
        }
        if (patch.getSubjectType() != null) {
            current.setSubjectType(patch.getSubjectType());
        }
        if (patch.getSubjectId() != null) {
            current.setSubjectId(patch.getSubjectId());
        }
        if (patch.getRuleValue() != null) {
            current.setRuleValue(patch.getRuleValue());
        }
        validate(current);
        int updated = ruleMapper.updateById(current);
        if (updated == 0) {
            throw new IllegalArgumentException("规则不存在或已删除: " + id);
        }
        return bumpAndPublish(current.getRuleKey());
    }

    public long deleteRule(long id) {
        int updated = ruleMapper.softDeleteById(id);
        if (updated == 0) {
            throw new IllegalArgumentException("规则不存在或已删除: " + id);
        }
        return bumpAndPublish(null);
    }

    public List<FlowRuleEntity> listActive() {
        return ruleMapper.listActive();
    }

    private long bumpAndPublish(String ruleKey) {
        long version = versionService.bump();
        log.info("flow rule changed: ruleKey={}, version={}", ruleKey,
                version);
        publisher.publishEvent(new FlowRuleChangedEvent(version, ruleKey));
        return version;
    }

    private void validate(FlowRuleEntity entity) {
        if (entity.getRuleKey() == null || entity.getRuleKey().isBlank()) {
            throw new IllegalArgumentException("ruleKey 必填");
        }
        String type = entity.getRuleType() == null ? ""
                : entity.getRuleType().toLowerCase(Locale.ROOT);
        if (!RULE_TYPES.contains(type)) {
            throw new IllegalArgumentException(
                    "rule_type 必须为 " + RULE_TYPES + " 之一: "
                            + entity.getRuleType());
        }
        entity.setRuleType(type);
        JsonNode body = parseJson(entity.getRuleValue());
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException(
                    "rule_value 必须为合法 JSON 对象: " + entity.getRuleValue());
        }
        if ("retry".equals(type)) {
            validateRetryPolicy(body);
        }
    }

    /** 重试强管控（traffic-S）：高危写类工具 retriable 必须 false。 */
    private void validateRetryPolicy(JsonNode body) {
        boolean retriable = body.path("retriable").asBoolean(false);
        String tool = body.path("tool").asText("");
        if (retriable && isWriteTool(tool)) {
            throw new IllegalArgumentException(
                    "高危写类工具禁止自动重试: " + tool);
        }
    }

    private boolean isWriteTool(String tool) {
        String lower = tool.toLowerCase(Locale.ROOT);
        return WRITE_TOOL_MARKERS.stream().anyMatch(lower::contains);
    }

    private JsonNode parseJson(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(value);
        } catch (Exception ex) {
            log.warn("rule_value JSON 解析失败: {}", ex.getMessage());
            return null;
        }
    }
}
