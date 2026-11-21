package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.authz.mapper.AuthzPolicyMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置推送（tasks 3.6）：策略变更事件 → 全量序列化 → ConfigStore
 * （etcd 语义：version 防旧覆新；网关 watch 收到后本地裁决缓存失效）。
 */
@Service
public class ConfigPushService {

    public static final String CONFIG_KEY = "agent-gateway/config";
    public static final String FLOW_RULES_KEY = "agent-gateway/flow-rules";

    private static final Logger log = LoggerFactory.getLogger(ConfigPushService.class);

    private final AuthzPolicyMapper policyMapper;
    private final com.dubhehub.agentgateway.mapper.FlowRuleMapper
            flowRuleMapper;
    private final ConfigStore configStore;
    private final ObjectMapper objectMapper;

    public ConfigPushService(AuthzPolicyMapper policyMapper,
                             com.dubhehub.agentgateway.mapper.FlowRuleMapper
                                     flowRuleMapper,
                             ConfigStore configStore,
                             ObjectMapper objectMapper) {
        this.policyMapper = policyMapper;
        this.flowRuleMapper = flowRuleMapper;
        this.configStore = configStore;
        this.objectMapper = objectMapper;
    }

    @EventListener
    public void onPolicyChanged(PolicyChangedEvent event) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("version", event.version());
        config.put("policies", policyMapper.listActive());
        String payload;
        try {
            payload = objectMapper.writeValueAsString(config);
        } catch (JsonProcessingException ex) {
            log.error("config serialization failed: version={}",
                    event.version(), ex);
            throw new IllegalStateException("config serialization failed", ex);
        }
        boolean accepted = configStore.putIfNewer(
                CONFIG_KEY, payload, event.version());
        log.info("config push: version={}, accepted={}",
                event.version(), accepted);
    }

    /**
     * 流量规则变更（tasks 5.2）：全量序列化推 flow-rules 配置键，
     * 网关 watch 后热加载（重试参数免重启生效的前提）。
     */
    @EventListener
    public void onFlowRuleChanged(
            com.dubhehub.agentgateway.flow.FlowRuleChangedEvent event) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("version", event.version());
        config.put("rules", flowRuleMapper.listActive());
        String payload;
        try {
            payload = objectMapper.writeValueAsString(config);
        } catch (JsonProcessingException ex) {
            log.error("flow config serialization failed: version={}",
                    event.version(), ex);
            throw new IllegalStateException(
                    "flow config serialization failed", ex);
        }
        boolean accepted = configStore.putIfNewer(
                FLOW_RULES_KEY, payload, event.version());
        log.info("flow config push: version={}, accepted={}",
                event.version(), accepted);
    }
}
