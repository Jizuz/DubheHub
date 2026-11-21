package com.dubhehub.agentgateway.flow;

/** 流量规则变更事件（tasks 5.2）：push 模块监听后推送 flow-rules 配置键。 */
public record FlowRuleChangedEvent(long version, String ruleKey) {
}
