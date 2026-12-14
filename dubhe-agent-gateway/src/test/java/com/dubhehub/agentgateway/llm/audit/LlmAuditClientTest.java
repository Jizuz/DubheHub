package com.dubhehub.agentgateway.llm.audit;

import com.dubhehub.agentgateway.audit.AuditEvent;
import com.dubhehub.agentgateway.audit.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * LLM 管理动作审计汇链测试（进程内直调）：断言 {@link LlmAuditClient}
 * 把管理动作转为 {@code llm-admin} 分片的 {@link AuditEvent}，汇入与
 * agent 域同一条哈希链；且审计失败不阻断调用方（fire-and-forget）。
 */
class LlmAuditClientTest {

    private AuditService auditService;
    private LlmAuditClient client;

    @BeforeEach
    void setUp() {
        auditService = Mockito.mock(AuditService.class);
        client = new LlmAuditClient(auditService);
    }

    @Test
    void appendForwardsToAuditServiceWithLlmAdminShard() {
        client.append("llm_model_register", "med-compose", 1, null);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditService).append(Mockito.eq("llm-admin"), captor.capture());

        AuditEvent event = captor.getValue();
        assertEquals("llm_model_register", event.operateType());
        assertEquals("med-compose", event.subjectId());
        assertEquals("llm_model", event.subjectType());
        assertEquals(1, event.result());
        assertEquals("", event.errorMsg());
    }

    @Test
    void auditFailureDoesNotPropagateToCaller() {
        doThrow(new RuntimeException("audit shard unavailable"))
                .when(auditService).append(anyString(), any(AuditEvent.class));

        assertDoesNotThrow(() -> client.append(
                "llm_model_register", "med-compose", 0, "err"));
    }
}
