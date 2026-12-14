package com.dubhehub.agentgateway.llm.policy;

import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import com.dubhehub.agentgateway.llm.registry.mapper.LlmCandidateMapper;
import com.dubhehub.agentgateway.llm.registry.mapper.LlmModelMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * llm 策略同步：模型注册/候选链变更 → 构建策略 → 发布到 etcd。
 *
 * <p>键路径 {@code /dubhehub/llm_gateway/policy/{modelCode}}（契约声明）。
 * 版本进程内单调递增；跨副本由 etcd CAS（mod_revision 乐观锁）兜底防旧覆新。
 */
@Service
public class LlmPolicySyncService {

    private static final Logger log = LoggerFactory.getLogger(LlmPolicySyncService.class);

    private final LlmModelMapper modelMapper;
    private final LlmCandidateMapper candidateMapper;
    private final LlmPolicyBuilder builder;
    private final LlmPolicyPublisher publisher;
    /** 策略版本序列（epochMs 起点，进程内严格单调）。 */
    private final AtomicLong versionSeq = new AtomicLong(System.currentTimeMillis());

    public LlmPolicySyncService(LlmModelMapper modelMapper,
                                 LlmCandidateMapper candidateMapper,
                                 LlmPolicyBuilder builder,
                                 LlmPolicyPublisher publisher) {
        this.modelMapper = modelMapper;
        this.candidateMapper = candidateMapper;
        this.builder = builder;
        this.publisher = publisher;
    }

    /**
     * 同步指定 model_code 的策略。
     *
     * @return 是否发布成功（false = 版本不新或发布失败）
     */
    public boolean sync(String modelCode) {
        LlmModelEntity model = modelMapper.selectByCode(modelCode);
        if (model == null || model.getStatus() == null || model.getStatus() != 1) {
            log.warn("llm policy sync skip (model not active): modelCode={}", modelCode);
            return false;
        }
        List<LlmCandidateEntity> candidates =
                candidateMapper.listActive(modelCode);
        if (candidates.isEmpty()) {
            log.warn("llm policy sync skip (no candidates): modelCode={}", modelCode);
            return false;
        }
        long version = versionSeq.incrementAndGet();
        String payload = builder.build(model, candidates, version);
        String key = builder.policyKey(modelCode);
        boolean accepted = publisher.publish(key, payload, version);
        log.info("llm policy push: modelCode={}, candidates={}, version={}, accepted={}",
                modelCode, candidates.size(), version, accepted);
        return accepted;
    }

    /** 全量同步（启动预热 / 管理触发）。 */
    public int syncAll() {
        int count = 0;
        for (LlmModelEntity model : modelMapper.listActive()) {
            if (sync(model.getModelCode())) {
                count++;
            }
        }
        return count;
    }
}
