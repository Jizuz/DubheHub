package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.registry.ToolRegistryChangedEvent;
import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import com.dubhehub.agentgateway.registry.mapper.ToolMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 网关策略同步（unify-gateway G2：策略推送键对齐网关读取路径）。
 *
 * t_mcp_tool（仅 status=1）按 mcpId 聚合 → 网关 policy 形状序列化
 * （{version, timeouts:{}, tools{name:{level, required_scopes[], owner_param}}}）
 * → 推送新键 /apisix/agent_gateway/policy/{mcpId}
 * （数据面插件壳 core.etcd.get 读取路径，含 /apisix 前缀）。
 *
 * 设计约束：
 * - 只推新键，不动既有 agent-gateway/config 全量键（既有 e2e 零回归）；
 * - 版本进程内单调递增（epochMs 起点）；跨重启回退由 ConfigStore putIfNewer 拒绝兜底；
 * - 无 owner_param 的工具省略该键（数据面 Lua 端判 nil）；
 * - risk_level：2=高危写 → "L2"（在线裁决），其余 → "L1"（本地判定）。
 */
@Service
public class GatewayConfigSyncService {

    static final String POLICY_KEY_PREFIX = "/apisix/agent_gateway/policy/";

    private static final Logger log = LoggerFactory.getLogger(GatewayConfigSyncService.class);

    private final ToolMapper toolMapper;
    private final ConfigStore configStore;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** 策略版本序列：epochMs 起点，进程内严格单调 */
    private final AtomicLong versionSeq = new AtomicLong(System.currentTimeMillis());

    public GatewayConfigSyncService(ToolMapper toolMapper, ConfigStore configStore) {
        this.toolMapper = toolMapper;
        this.configStore = configStore;
    }

    /** 工具集市变更 → 同步该 mcpId 的策略键。 */
    @EventListener
    public void onToolChanged(ToolRegistryChangedEvent event) {
        syncMcp(event.mcpId());
    }

    /** 全量同步（启动预热 / 管理触发）：覆盖全部活跃 mcpId。 */
    public void syncAll() {
        toolMapper.findAllActive().stream()
                .map(McpToolEntity::getMcpId)
                .distinct()
                .forEach(this::syncMcp);
    }

    private void syncMcp(String mcpId) {
        List<McpToolEntity> tools = toolMapper.findAllActive().stream()
                .filter(t -> mcpId.equals(t.getMcpId()))
                .toList();
        if (tools.isEmpty()) {
            log.info("gateway policy sync skip (no active tools): mcpId={}", mcpId);
            return;
        }
        long version = versionSeq.incrementAndGet();
        String payload = serialize(buildPolicy(tools, version));
        boolean accepted = configStore.putIfNewer(
                POLICY_KEY_PREFIX + mcpId, payload, version);
        log.info("gateway policy push: mcpId={}, tools={}, version={}, accepted={}",
                mcpId, tools.size(), version, accepted);
    }

    private Map<String, Object> buildPolicy(List<McpToolEntity> tools, long version) {
        Map<String, Object> policyTools = new LinkedHashMap<>();
        for (McpToolEntity tool : tools) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("level", tool.getRiskLevel() != null && tool.getRiskLevel() == 2 ? "L2" : "L1");
            meta.put("required_scopes", splitScopes(tool.getRequiredScopes()));
            if (tool.getOwnerParam() != null && !tool.getOwnerParam().isBlank()) {
                meta.put("owner_param", tool.getOwnerParam());
            }
            policyTools.put(tool.getToolName(), meta);
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("version", version);
        policy.put("timeouts", Map.of());
        policy.put("tools", policyTools);
        return policy;
    }

    private String serialize(Map<String, Object> policy) {
        try {
            return objectMapper.writeValueAsString(policy);
        } catch (Exception e) {
            throw new IllegalStateException("gateway policy serialization failed", e);
        }
    }

    private static List<String> splitScopes(String requiredScopes) {
        List<String> out = new ArrayList<>();
        if (requiredScopes != null) {
            for (String s : requiredScopes.split(",")) {
                String trimmed = s.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        }
        return out;
    }
}
