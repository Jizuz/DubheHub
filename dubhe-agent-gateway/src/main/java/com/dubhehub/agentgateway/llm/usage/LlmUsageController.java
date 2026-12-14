package com.dubhehub.agentgateway.llm.usage;

import com.dubhehub.agentgateway.llm.usage.entity.LlmUsageEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 用量上报与查询 API。
 *
 * <p>{@code POST /internal/llm/usage/report} —— 数据面代理的上报入口
 * （对应方案 §5.2 接口契约；幂等，按 request_id 去重）。
 */
@RestController
@RequestMapping("/internal/llm/usage")
public class LlmUsageController {

    private final LlmUsageService service;

    public LlmUsageController(LlmUsageService service) {
        this.service = service;
    }

    @PostMapping("/report")
    public ResponseEntity<Map<String, Object>> report(
            @RequestBody LlmUsageEntity usage) {
        try {
            boolean created = service.record(usage);
            return ResponseEntity.ok(Map.of(
                    "ok", true, "created", created,
                    "request_id", usage.getRequestId()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", ex.getMessage()));
        }
    }

    @GetMapping
    public List<LlmUsageEntity> list(@RequestParam String uid,
                                     @RequestParam String modelCode,
                                     @RequestParam(defaultValue = "50") int limit) {
        return service.listRecent(uid, modelCode, limit);
    }
}
