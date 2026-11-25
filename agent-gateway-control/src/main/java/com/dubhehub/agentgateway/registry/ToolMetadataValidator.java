package com.dubhehub.agentgateway.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * 工具注册元数据校验器（specs agent-gateway/registry S1/S2）。
 *
 * <p>S1：required_scopes 模板必须符合 {domain}:{resource_id}:{action} 三段语法，
 * 占位符 {owner} 仅允许出现在 resource_id 段（design §4.2）；
 * S2：owner_param 指向的参数必须存在于工具入参 schema 的 properties。</p>
 */
@Component
public class ToolMetadataValidator {

    /** 普通段（domain/action/resource 实值）：字母数字下划线连字符。 */
    private static final String SEGMENT = "[A-Za-z0-9_\\-]+";

    /** resource_id 段占位符（从请求 params 的 owner_param 取值填充）。 */
    static final String OWNER_PLACEHOLDER = "{owner}";

    private final ObjectMapper mapper = new ObjectMapper();

    /** 校验单个 scope 模板，非法即抛出 IllegalArgumentException（S1）。 */
    public void validateScopeTemplate(String scopeTemplate) {
        if (scopeTemplate == null || scopeTemplate.isBlank()) {
            throw new IllegalArgumentException("scope 模板不能为空");
        }
        String[] parts = scopeTemplate.split(":", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException(
                    "scope 模板必须为 {domain}:{resource_id}:{action} 三段: "
                            + scopeTemplate);
        }
        if (!parts[0].matches(SEGMENT)) {
            throw new IllegalArgumentException(
                    "scope 模板 domain 段非法（不允许占位符或空值）: " + scopeTemplate);
        }
        if (!isResourceSegment(parts[1])) {
            throw new IllegalArgumentException(
                    "scope 模板 resource_id 段非法（仅允许实值或 {owner} 占位符）: "
                            + scopeTemplate);
        }
        if (!parts[2].matches(SEGMENT)) {
            throw new IllegalArgumentException(
                    "scope 模板 action 段非法（不允许占位符或空值）: " + scopeTemplate);
        }
    }

    private boolean isResourceSegment(String segment) {
        // unify-gateway：`*` 允许作为 resource 段——无资源归属工具（weather:*:read）
        // 与 L2 高危写（rights:*:write，资源粒度由在线裁决细化）的声明形态；
        // 网关侧该通配仅被 claims 中的字面 * 命中（scope_matches 语义）
        return OWNER_PLACEHOLDER.equals(segment)
                || "*".equals(segment)
                || segment.matches(SEGMENT);
    }

    /** 校验逗号分隔的多个 scope 模板。 */
    public void validateRequiredScopes(String requiredScopes) {
        if (requiredScopes == null || requiredScopes.isBlank()) {
            return;
        }
        for (String template : requiredScopes.split(",")) {
            validateScopeTemplate(template.trim());
        }
    }

    /** 校验 owner_param 存在于入参 schema 的 properties（S2）。 */
    public void validateOwnerParam(String ownerParam, String inputSchemaJson) {
        if (ownerParam == null || ownerParam.isBlank()) {
            return;
        }
        JsonNode root;
        try {
            root = mapper.readTree(inputSchemaJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("入参 schema 不是合法 JSON", e);
        }
        Set<String> propertyNames = new HashSet<>();
        root.path("properties").fieldNames()
                .forEachRemaining(propertyNames::add);
        if (propertyNames.isEmpty()) {
            throw new IllegalArgumentException("入参 schema 缺少 properties 声明");
        }
        if (!propertyNames.contains(ownerParam)) {
            throw new IllegalArgumentException(
                    "owner_param 指向的参数不存在于入参 schema: " + ownerParam);
        }
    }
}
