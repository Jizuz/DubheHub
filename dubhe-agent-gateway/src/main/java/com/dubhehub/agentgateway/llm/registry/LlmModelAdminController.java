package com.dubhehub.agentgateway.llm.registry;

import com.dubhehub.agentgateway.llm.audit.LlmAuditClient;
import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 模型注册表与候选链管理 API。
 *
 * <p>路径与内部隔离：{@code /internal/llm/*}——与 agent 各域端点同受
 * 统一控制面 {@code InternalAccessFilter} 的代码保证（内网 IP 白名单 +
 * 内部 token 双校验，不再依赖部署约定）。
 */
@RestController
@RequestMapping("/internal/llm")
public class LlmModelAdminController {

    private final LlmModelRegistryService service;
    private final LlmAuditClient audit;

    public LlmModelAdminController(LlmModelRegistryService service,
                                   LlmAuditClient audit) {
        this.service = service;
        this.audit = audit;
    }

    @GetMapping("/models")
    public List<LlmModelEntity> listModels() {
        return service.listModels();
    }

    @PostMapping("/models")
    public ResponseEntity<Map<String, Object>> register(
            @RequestBody LlmModelEntity model) {
        try {
            LlmModelEntity saved = service.register(model);
            audit.append("llm_model_register", saved.getModelCode(), 1, null);
            return ResponseEntity.ok(Map.of(
                    "ok", true, "id", saved.getId(),
                    "model_code", saved.getModelCode()));
        } catch (IllegalArgumentException ex) {
            audit.append("llm_model_register",
                    model == null ? "" : model.getModelCode(), 0, ex.getMessage());
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", ex.getMessage()));
        }
    }

    @GetMapping("/models/{modelCode}/candidates")
    public List<LlmCandidateEntity> listCandidates(
            @PathVariable String modelCode) {
        return service.listCandidates(modelCode);
    }

    @PostMapping("/candidates")
    public ResponseEntity<Map<String, Object>> addCandidate(
            @RequestBody LlmCandidateEntity candidate) {
        try {
            LlmCandidateEntity saved = service.addCandidate(candidate);
            audit.append("llm_candidate_add", saved.getModelCode(), 1, null);
            return ResponseEntity.ok(Map.of(
                    "ok", true, "id", saved.getId(),
                    "model_code", saved.getModelCode(),
                    "seq", saved.getSeq()));
        } catch (IllegalArgumentException ex) {
            audit.append("llm_candidate_add",
                    candidate == null ? "" : candidate.getModelCode(), 0,
                    ex.getMessage());
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", ex.getMessage()));
        }
    }
}
