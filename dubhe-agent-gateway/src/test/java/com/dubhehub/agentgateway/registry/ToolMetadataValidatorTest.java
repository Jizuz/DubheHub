package com.dubhehub.agentgateway.registry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 1.1（红）：注册元数据校验器。
 * registry-S1：required_scopes=["ehr:read"] 缺 resource_id 段 → 拒绝；
 * registry-S2：owner_param="patientNo" 不在入参 schema（recordId/timeRange）→ 拒绝。
 */
class ToolMetadataValidatorTest {

    private final ToolMetadataValidator validator = new ToolMetadataValidator();

    private static final String SCHEMA_RECORD_TIME =
            "{\"type\":\"object\",\"properties\":{"
                    + "\"recordId\":{\"type\":\"string\"},"
                    + "\"timeRange\":{\"type\":\"string\"}}}";

    // ---- registry-S1：scope 模板三段语法 ----

    @Test
    void rejectsScopeTemplateMissingResourceSegment() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> validator.validateScopeTemplate("ehr:read"),
                "缺 resource_id 段的 scope 模板必须被拒绝");
        assertTrue(ex.getMessage().contains("scope"),
                "错误信息应指明 scope 模板问题: " + ex.getMessage());
    }

    @Test
    void rejectsScopeTemplateWithEmptySegment() {
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateScopeTemplate("ehr::read"),
                "空段必须被拒绝");
    }

    @Test
    void acceptsValidThreeSegmentScopeTemplate() {
        assertDoesNotThrow(() -> validator.validateScopeTemplate("ehr:rec-1:read"));
    }

    // ---- unify-gateway：无资源归属工具的通配资源段（如天气/门店/知识库检索）----
    // 预期 scope 中的 * 只能被 claims 中的字面 * 命中（网关 scope_matches 语义），
    // 用于"不绑定具体资源、任何持有对应域通配权限方可调用"的工具声明。

    @Test
    void acceptsWildcardResourceSegmentForNonOwnedTools() {
        assertDoesNotThrow(() -> validator.validateScopeTemplate("weather:*:read"),
                "无资源归属工具（天气）应允许通配资源段");
        assertDoesNotThrow(() -> validator.validateScopeTemplate("store:*:read"));
        assertDoesNotThrow(() -> validator.validateScopeTemplate("kb:*:read"));
        assertDoesNotThrow(() -> validator.validateScopeTemplate("rights:*:write"),
                "L2 高危写（资源粒度由在线裁决细化）应允许通配资源段");
    }

    @Test
    void acceptsWildcardResourceInCommaSeparatedList() {
        assertDoesNotThrow(() -> validator.validateRequiredScopes(
                "weather:*:read,store:*:read"));
    }

    @Test
    void acceptsOwnerPlaceholderOnlyInResourceSegment() {
        assertDoesNotThrow(() -> validator.validateScopeTemplate("ehr:{owner}:read"));
    }

    @Test
    void rejectsOwnerPlaceholderOutsideResourceSegment() {
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateScopeTemplate("{tenant}:rec-1:read"),
                "占位符仅允许出现在 resource_id 段");
    }

    // ---- registry-S2：owner_param 必须存在于入参 schema ----

    @Test
    void rejectsOwnerParamAbsentFromInputSchema() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> validator.validateOwnerParam("patientNo", SCHEMA_RECORD_TIME),
                "owner_param 指向不存在的参数必须被拒绝");
        assertTrue(ex.getMessage().contains("patientNo"),
                "错误信息应指明问题参数: " + ex.getMessage());
    }

    @Test
    void acceptsOwnerParamPresentInInputSchema() {
        assertDoesNotThrow(() -> validator.validateOwnerParam("recordId", SCHEMA_RECORD_TIME));
    }

    @Test
    void rejectsOwnerParamWhenSchemaIsNotJson() {
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateOwnerParam("recordId", "not-a-json"));
    }
}
