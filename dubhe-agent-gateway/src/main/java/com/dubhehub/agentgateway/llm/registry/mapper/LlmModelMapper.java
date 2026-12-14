package com.dubhehub.agentgateway.llm.registry.mapper;

import com.dubhehub.agentgateway.llm.registry.entity.LlmModelEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** t_llm_model 数据访问（模型注册表）。 */
@Mapper
public interface LlmModelMapper {

    @Insert("INSERT INTO t_llm_model (model_code, provider, upstream_model, "
            + "base_url, credential_id, capabilities, context_window, "
            + "fallback_allowed, min_quality_tier, status) VALUES "
            + "(#{modelCode}, #{provider}, #{upstreamModel}, #{baseUrl}, "
            + "#{credentialId}, #{capabilities}, #{contextWindow}, "
            + "COALESCE(#{fallbackAllowed}, 1), #{minQualityTier}, "
            + "COALESCE(#{status}, 1))")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(LlmModelEntity entity);

    @Update("UPDATE t_llm_model SET provider = #{provider}, "
            + "upstream_model = #{upstreamModel}, base_url = #{baseUrl}, "
            + "credential_id = #{credentialId}, capabilities = #{capabilities}, "
            + "context_window = #{contextWindow}, "
            + "fallback_allowed = #{fallbackAllowed}, "
            + "min_quality_tier = #{minQualityTier} "
            + "WHERE id = #{id} AND status = 1")
    int updateById(LlmModelEntity entity);

    @Update("UPDATE t_llm_model SET status = 0 WHERE id = #{id} AND status = 1")
    int softDeleteById(@Param("id") long id);

    @Select("SELECT id, model_code, provider, upstream_model, base_url, "
            + "credential_id, capabilities, context_window, fallback_allowed, "
            + "min_quality_tier, status FROM t_llm_model WHERE model_code = #{modelCode}")
    LlmModelEntity selectByCode(@Param("modelCode") String modelCode);

    @Select("SELECT id, model_code, provider, upstream_model, base_url, "
            + "credential_id, capabilities, context_window, fallback_allowed, "
            + "min_quality_tier, status FROM t_llm_model WHERE status = 1 "
            + "ORDER BY model_code ASC")
    List<LlmModelEntity> listActive();
}
