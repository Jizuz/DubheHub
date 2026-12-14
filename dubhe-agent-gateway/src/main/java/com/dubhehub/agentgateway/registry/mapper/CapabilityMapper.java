package com.dubhehub.agentgateway.registry.mapper;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 能力集市查询：t_mcp_tool JOIN t_authz_policy，仅返回 RBAC 授权工具（registry-S3）。 */
@Mapper
public interface CapabilityMapper {

    @Select("SELECT DISTINCT t.id, t.mcp_id, t.tool_name, t.input_schema, "
            + "t.output_schema, t.read_write_tag, t.required_scopes, t.owner_param, "
            + "t.desensitize_strategy_id, t.sensitive_fields, t.status "
            + "FROM t_mcp_tool t "
            + "JOIN t_authz_policy p "
            + "  ON p.mcp_id = t.mcp_id AND p.tool_name = t.tool_name "
            + "WHERE p.subject_type = 'agent' AND p.subject_id = #{agentId} "
            + "  AND p.status = 1 "
            + "  AND (p.start_time IS NULL OR p.start_time <= NOW()) "
            + "  AND (p.end_time IS NULL OR p.end_time >= NOW()) "
            + "  AND t.status = 1")
    List<McpToolEntity> listAuthorizedTools(@Param("agentId") String agentId);
}
