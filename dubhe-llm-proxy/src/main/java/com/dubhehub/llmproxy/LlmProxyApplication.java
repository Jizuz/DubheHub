package com.dubhehub.llmproxy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * DubheHub 模型调用数据面（llm-proxy）。
 *
 * <p>OpenAI 兼容代理：YiBot 只把 LangChain 的 base_url 指向本服务，其余零改动。
 * 承担：路由（model_code → 候选链）、故障兜底（分类/重试/切换）、熔断、
 * 模型维度限流（RPM/TPM）、凭证实时取用、token 与成本计量上报。
 *
 * <p><b>三条不可让步的约束</b>（见《LLM 网关设计方案》D2/D5/D12）：
 * <ol>
 *   <li><b>协议透明</b>：除注入 Authorization 与补 stream_options 外，
 *       请求体逐字节透传；响应体原样返回——否则击穿 YiBot 的
 *       with_structured_output / bind_tools；</li>
 *   <li><b>凭证不缓存</b>：每次调用实时向 dubhe-agent-gateway 取明文，
 *       用后即焚（D5 铁律不放宽）；</li>
 *   <li><b>审计只记元数据</b>：prompt 与响应正文含 PHI，不入审计（D12）。</li>
 * </ol>
 *
 * <p>与控制面的关系见方案 §14：控制面按产品域分为 dubhe-agent-gateway 与
 * dubhe-llm；本应用与它们是「数据面 ↔ 控制面」关系，与 APISIX 并列而非从属。
 */
@SpringBootApplication
public class LlmProxyApplication {

    public static void main(String[] args) {
        SpringApplication.run(LlmProxyApplication.class, args);
    }
}
