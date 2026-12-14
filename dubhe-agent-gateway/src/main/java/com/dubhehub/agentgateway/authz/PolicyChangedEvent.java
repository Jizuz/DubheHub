package com.dubhehub.agentgateway.authz;

/** 策略变更版本事件（authz-S 策略缓存主动失效）：push 模块监听后推送 etcd。 */
public record PolicyChangedEvent(long version, String subjectId) {
}
