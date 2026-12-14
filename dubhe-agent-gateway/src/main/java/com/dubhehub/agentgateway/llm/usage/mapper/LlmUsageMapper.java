package com.dubhehub.agentgateway.llm.usage.mapper;

import com.dubhehub.agentgateway.llm.usage.entity.LlmUsageEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** t_llm_usage 数据访问（用量账本；request_id 幂等）。 */
@Mapper
public interface LlmUsageMapper {

    @Insert("INSERT INTO t_llm_usage (request_id, uid, model_code, provider, "
            + "upstream_model, prompt_tokens, completion_tokens, cached_tokens, "
            + "cost_amount, latency_ms, http_status, attempt_count, "
            + "fallback_from, cache_hit, error_kind) VALUES (#{requestId}, "
            + "#{uid}, #{modelCode}, #{provider}, #{upstreamModel}, "
            + "COALESCE(#{promptTokens}, 0), COALESCE(#{completionTokens}, 0), "
            + "COALESCE(#{cachedTokens}, 0), COALESCE(#{costAmount}, 0), "
            + "COALESCE(#{latencyMs}, 0), #{httpStatus}, "
            + "COALESCE(#{attemptCount}, 1), #{fallbackFrom}, "
            + "COALESCE(#{cacheHit}, 0), #{errorKind})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(LlmUsageEntity entity);

    @Select("SELECT id, request_id, uid, model_code, provider, "
            + "upstream_model, prompt_tokens, completion_tokens, cached_tokens, "
            + "cost_amount, latency_ms, http_status, attempt_count, "
            + "fallback_from, cache_hit, error_kind FROM t_llm_usage "
            + "WHERE request_id = #{requestId}")
    LlmUsageEntity selectByRequestId(@Param("requestId") String requestId);

    @Select("SELECT id, request_id, uid, model_code, provider, "
            + "upstream_model, prompt_tokens, completion_tokens, cached_tokens, "
            + "cost_amount, latency_ms, http_status, attempt_count, "
            + "fallback_from, cache_hit, error_kind FROM t_llm_usage "
            + "WHERE uid = #{uid} AND model_code = #{modelCode} "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<LlmUsageEntity> listRecent(@Param("uid") String uid,
                                     @Param("modelCode") String modelCode,
                                     @Param("limit") int limit);
}
