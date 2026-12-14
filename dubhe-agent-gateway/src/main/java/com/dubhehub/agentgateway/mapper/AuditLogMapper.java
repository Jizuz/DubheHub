package com.dubhehub.agentgateway.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/** t_audit_log 数据访问（追加 + 只读；无更新/删除方法——audit-S4）。 */
@Mapper
public interface AuditLogMapper {

    /** 同分片上一条（hash/seq），无则空（视为创世）。 */
    @Select("SELECT hash_sign AS hashSign, seq FROM t_audit_log "
            + "WHERE shard_id = #{shardId} ORDER BY seq DESC LIMIT 1")
    Map<String, Object> lastOfShard(@Param("shardId") String shardId);

    @Insert("INSERT INTO t_audit_log (trace_id, subject_type, subject_id, "
            + "agent_id, mcp_id, tool_name, resource_id, operate_type, "
            + "result, error_msg, hash_sign, prev_hash, shard_id, seq) "
            + "VALUES (#{traceId}, #{subjectType}, #{subjectId}, #{agentId}, "
            + "#{mcpId}, #{toolName}, #{resourceId}, #{operateType}, "
            + "#{result}, #{errorMsg}, #{hashSign}, #{prevHash}, "
            + "#{shardId}, #{seq})")
    int append(@Param("traceId") String traceId,
               @Param("subjectType") String subjectType,
               @Param("subjectId") String subjectId,
               @Param("agentId") String agentId,
               @Param("mcpId") String mcpId,
               @Param("toolName") String toolName,
               @Param("resourceId") String resourceId,
               @Param("operateType") String operateType,
               @Param("result") int result,
               @Param("errorMsg") String errorMsg,
               @Param("hashSign") String hashSign,
               @Param("prevHash") String prevHash,
               @Param("shardId") String shardId,
               @Param("seq") long seq);

    /** 片内全链按 seq 升序（链校验与只读查询）。 */
    @Select("SELECT trace_id, subject_type, subject_id, agent_id, mcp_id, "
            + "tool_name, resource_id, operate_type, result, error_msg, "
            + "hash_sign, prev_hash, seq FROM t_audit_log "
            + "WHERE shard_id = #{shardId} ORDER BY seq ASC")
    List<Map<String, Object>> listByShard(@Param("shardId") String shardId);

    /** 按 traceId 检索全链路事件（audit-S1，别名驼峰输出）。 */
    @Select("SELECT trace_id AS traceId, subject_type AS subjectType, "
            + "subject_id AS subjectId, agent_id AS agentId, "
            + "mcp_id AS mcpId, tool_name AS toolName, "
            + "resource_id AS resourceId, operate_type AS operateType, "
            + "result, error_msg AS errorMsg, operate_time AS operateTime "
            + "FROM t_audit_log WHERE trace_id = #{traceId} "
            + "ORDER BY operate_time ASC, id ASC")
    List<Map<String, Object>> listByTraceId(@Param("traceId") String traceId);
}
