package com.dubhehub.agentgateway.authz.mapper;

import com.dubhehub.agentgateway.authz.entity.PolicyEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

/** t_authz_policy 数据访问（全部预编译参数化）。 */
@Mapper
public interface AuthzPolicyMapper {

    /** 全量活跃策略（推送模块序列化全量配置用）。 */
    @Select("SELECT subject_id, mcp_id, tool_name, scope_pattern "
            + "FROM t_authz_policy WHERE status = 1")
    List<Map<String, Object>> listActive();

    /** 某 agent 对工具的生效策略（status=1 且时间窗覆盖当前时刻）。 */
    @Select("SELECT id, scope_pattern FROM t_authz_policy "
            + "WHERE subject_type = 'agent' AND subject_id = #{agentId} "
            + "AND mcp_id = #{mcpId} AND tool_name = #{toolName} "
            + "AND status = 1 "
            + "AND (start_time IS NULL OR start_time <= NOW()) "
            + "AND (end_time IS NULL OR end_time >= NOW())")
    List<Map<String, Object>> findActivePatterns(
            @Param("agentId") String agentId,
            @Param("mcpId") String mcpId,
            @Param("toolName") String toolName);

    @Insert("INSERT INTO t_authz_policy (subject_type, subject_id, mcp_id, "
            + "tool_name, scope_pattern, start_time, end_time, status) "
            + "VALUES (#{subjectType}, #{subjectId}, #{mcpId}, #{toolName}, "
            + "#{scopePattern}, #{startTime}, #{endTime}, 1)")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(PolicyEntity entity);

    @Update("UPDATE t_authz_policy SET subject_type = #{subjectType}, "
            + "subject_id = #{subjectId}, mcp_id = #{mcpId}, "
            + "tool_name = #{toolName}, scope_pattern = #{scopePattern}, "
            + "start_time = #{startTime}, end_time = #{endTime} "
            + "WHERE id = #{id}")
    int updateById(PolicyEntity entity);

    /** 软删（保留审计线索），仅活跃行可删（幂等）。 */
    @Update("UPDATE t_authz_policy SET status = 0 "
            + "WHERE id = #{id} AND status = 1")
    int softDeleteById(@Param("id") long id);
}
