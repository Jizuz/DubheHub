package com.dubhehub.agentgateway.registry.mapper;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** t_mcp_tool 数据访问（预编译参数化，禁止拼接）。 */
@Mapper
public interface ToolMapper {

    /** 幂等注册：uk_mcp_tool 冲突时更新元数据（集市注册的 upsert 语义）。 */
    @Insert("INSERT INTO t_mcp_tool (mcp_id, tool_name, input_schema, output_schema, "
            + "read_write_tag, required_scopes, owner_param, desensitize_strategy_id, "
            + "sensitive_fields, status, risk_level) "
            + "VALUES (#{mcpId}, #{toolName}, #{inputSchema}, #{outputSchema}, "
            + "#{readWriteTag}, #{requiredScopes}, #{ownerParam}, #{desensitizeStrategyId}, "
            + "#{sensitiveFields}, #{status}, #{riskLevel}) "
            + "ON DUPLICATE KEY UPDATE input_schema = VALUES(input_schema), "
            + "output_schema = VALUES(output_schema), "
            + "read_write_tag = VALUES(read_write_tag), "
            + "required_scopes = VALUES(required_scopes), "
            + "owner_param = VALUES(owner_param), "
            + "desensitize_strategy_id = VALUES(desensitize_strategy_id), "
            + "sensitive_fields = VALUES(sensitive_fields), "
            + "status = VALUES(status), "
            + "risk_level = VALUES(risk_level)")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int upsert(McpToolEntity entity);

    @Select("SELECT COUNT(*) FROM t_mcp_tool WHERE mcp_id = #{mcpId} "
            + "AND tool_name = #{toolName}")
    int countByMcpAndTool(@Param("mcpId") String mcpId,
                          @Param("toolName") String toolName);

    @Select("SELECT id, mcp_id, tool_name, input_schema, output_schema, read_write_tag, "
            + "required_scopes, owner_param, desensitize_strategy_id, sensitive_fields, "
            + "status, risk_level FROM t_mcp_tool WHERE mcp_id = #{mcpId} AND tool_name = #{toolName}")
    McpToolEntity findByMcpAndTool(@Param("mcpId") String mcpId,
                                   @Param("toolName") String toolName);

    @Select("SELECT id, mcp_id, tool_name, input_schema, output_schema, read_write_tag, "
            + "required_scopes, owner_param, desensitize_strategy_id, sensitive_fields, "
            + "status, risk_level FROM t_mcp_tool WHERE status = 1")
    List<McpToolEntity> findAllActive();
}
