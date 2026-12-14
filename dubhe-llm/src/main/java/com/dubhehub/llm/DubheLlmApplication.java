package com.dubhehub.llm;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * DubheHub LLM 治理控制面（dubhe-llm）。
 *
 * <p>职责边界（见 LLM网关设计方案.md §14）：
 * <ul>
 *   <li>模型注册表与候选链（t_llm_model / t_llm_candidate）——治理维度是
 *       <b>业务语义别名 model_code</b>，厂商模型只是可替换的实现细节；</li>
 *   <li>价目（t_llm_price，版本化）与用量账本（t_llm_usage，成本归因）；</li>
 *   <li>llm 策略下发（etcd /dubhehub/llm_gateway/policy/{modelCode}）——
 *       契约见 contracts/llm-policy.json。</li>
 * </ul>
 *
 * <p><b>不负责</b>（刻意与 dubhe-agent-gateway 分工）：
 * 凭证托管（vault 信封加密）与审计哈希链<b>不在此实现</b>——
 * 凭证由数据面代理直接向 dubhe-agent-gateway 的 /internal/credential/get
 * 实时取用（D5 铁律不放宽，proxy 不缓存明文）；本应用的审计写入经
 * /internal/audit/ingest 汇入同一条哈希链（audit-S4 审计不可删除）。
 */
@SpringBootApplication
public class DubheLlmApplication {

    public static void main(String[] args) {
        SpringApplication.run(DubheLlmApplication.class, args);
    }
}
