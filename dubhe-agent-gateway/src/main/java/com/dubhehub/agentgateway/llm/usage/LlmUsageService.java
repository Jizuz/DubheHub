package com.dubhehub.agentgateway.llm.usage;

import com.dubhehub.agentgateway.llm.usage.entity.LlmUsageEntity;
import com.dubhehub.agentgateway.llm.usage.mapper.LlmUsageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 用量账本服务（成本归因的真值落点）。
 *
 * <p>幂等：{@code request_id} 唯一键——数据面代理重传同一请求不会重复计费
 * （对应 t_llm_usage.uk_request）。
 */
@Service
public class LlmUsageService {

    private static final Logger log = LoggerFactory.getLogger(LlmUsageService.class);

    private final LlmUsageMapper usageMapper;

    public LlmUsageService(LlmUsageMapper usageMapper) {
        this.usageMapper = usageMapper;
    }

    /**
     * 记录一条用量。
     *
     * @return true = 新增；false = 幂等命中（已存在，未重复计费）
     */
    public boolean record(LlmUsageEntity usage) {
        if (usage.getRequestId() == null || usage.getRequestId().isBlank()) {
            throw new IllegalArgumentException("request_id 必填（幂等键）");
        }
        if (usage.getUid() == null || usage.getUid().isBlank()) {
            throw new IllegalArgumentException("uid 必填（计量主体）");
        }
        if (usage.getModelCode() == null || usage.getModelCode().isBlank()) {
            throw new IllegalArgumentException("model_code 必填");
        }
        if (usageMapper.selectByRequestId(usage.getRequestId()) != null) {
            log.info("llm usage idempotent hit: requestId={}", usage.getRequestId());
            return false;
        }
        usageMapper.insert(usage);
        return true;
    }

    public List<LlmUsageEntity> listRecent(String uid, String modelCode, int limit) {
        int capped = Math.min(Math.max(limit, 1), 200);
        return usageMapper.listRecent(uid, modelCode, capped);
    }
}
