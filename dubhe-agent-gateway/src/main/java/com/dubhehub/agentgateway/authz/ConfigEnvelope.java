package com.dubhehub.agentgateway.authz;

/** 配置信封：单调递增 version + 序列化 payload（网关侧按 version 判新旧）。 */
public record ConfigEnvelope(long version, String payload) {
}
