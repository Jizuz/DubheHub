package com.dubhehub.llm.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * 审计写入客户端：把本应用的管理动作汇入 <b>dubhe-agent-gateway 的同一条
 * 哈希链</b>（{@code POST /internal/audit/ingest}）。
 *
 * <p>刻意<b>不另起审计体系</b>：另建哈希链会产生第二条不可篡改链，
 * 运维与合规查询都要面对两条链；且分片单写者语义在同一条链上才成立
 * （见方案 §12.5）。本应用使用独立分片 {@code llm-admin}，避免与其它写入方
 * 争抢同一 {@code (shard_id, seq)}。
 *
 * <p>审计失败<b>不阻断</b>主流程（与既有「计量失败不影响主流程」同取向）。
 */
@Component
public class LlmAuditClient {

    private static final Logger log = LoggerFactory.getLogger(LlmAuditClient.class);

    private final RestClient restClient;
    private final String internalToken;
    private final String shardId;

    public LlmAuditClient(
            RestClient.Builder builder,
            @Value("${dubhe-llm.audit.base-url:http://127.0.0.1:18081}") String baseUrl,
            @Value("${dubhe-llm.audit.internal-token:}") String internalToken,
            @Value("${dubhe-llm.audit.shard-id:llm-admin}") String shardId) {
        this.restClient = builder.baseUrl(baseUrl).build();
        this.internalToken = internalToken;
        this.shardId = shardId;
    }

    /**
     * 上报一条审计事件（失败仅记日志，不抛）。
     *
     * @param operateType 操作类型（如 llm_model_register / llm_candidate_add）
     * @param subjectId   主体标识（如 model_code）
     * @param result      0 失败 / 1 成功
     */
    public void append(String operateType, String subjectId, int result,
                        String errorMsg) {
        Map<String, Object> event = Map.of(
                "trace_id", "",
                "subject_type", "llm_model",
                "subject_id", subjectId == null ? "" : subjectId,
                "agent_id", "",
                "mcp_id", "",
                "tool_name", "",
                "resource_id", "",
                "operate_type", operateType,
                "result", result,
                "error_msg", errorMsg == null ? "" : errorMsg);
        try {
            restClient.post()
                    .uri("/internal/audit/ingest")
                    .header("X-Internal-Token", internalToken)
                    .body(Map.of("shardId", shardId, "events", List.of(event)))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.error("llm audit append failed: operateType={}, subjectId={}, err={}",
                    operateType, subjectId, e.getMessage());
        }
    }
}
