package com.dubhehub.agentgateway.llm.registry.mapper;

import com.dubhehub.agentgateway.llm.registry.entity.LlmCandidateEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** t_llm_candidate 数据访问（候选链，seq 升序 = 切换顺序）。 */
@Mapper
public interface LlmCandidateMapper {

    @Insert("INSERT INTO t_llm_candidate (model_code, seq, provider, "
            + "upstream_model, base_url, credential_id, timeout_ms, weight, "
            + "status) VALUES (#{modelCode}, #{seq}, #{provider}, "
            + "#{upstreamModel}, #{baseUrl}, #{credentialId}, "
            + "COALESCE(#{timeoutMs}, 30000), COALESCE(#{weight}, 100), "
            + "COALESCE(#{status}, 1))")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(LlmCandidateEntity entity);

    @Update("UPDATE t_llm_candidate SET seq = #{seq}, provider = #{provider}, "
            + "upstream_model = #{upstreamModel}, base_url = #{baseUrl}, "
            + "credential_id = #{credentialId}, timeout_ms = #{timeoutMs}, "
            + "weight = #{weight} WHERE id = #{id} AND status = 1")
    int updateById(LlmCandidateEntity entity);

    @Update("UPDATE t_llm_candidate SET status = 0 WHERE id = #{id} AND status = 1")
    int softDeleteById(@Param("id") long id);

    @Select("SELECT id, model_code, seq, provider, upstream_model, base_url, "
            + "credential_id, timeout_ms, weight, status FROM t_llm_candidate "
            + "WHERE model_code = #{modelCode} AND status = 1 ORDER BY seq ASC")
    List<LlmCandidateEntity> listByModelCode(@Param("modelCode") String modelCode);

    @Select("SELECT id, model_code, seq, provider, upstream_model, base_url, "
            + "credential_id, timeout_ms, weight, status FROM t_llm_candidate "
            + "WHERE model_code = #{modelCode} AND status = 1 ORDER BY seq ASC")
    List<LlmCandidateEntity> listActive(@Param("modelCode") String modelCode);

    @Update("UPDATE t_llm_candidate SET status = 0 WHERE model_code = #{modelCode}")
    int softDeleteByModelCode(@Param("modelCode") String modelCode);
}
