package com.dubhehub.agentgateway.authz.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** t_agent_token_audit 数据访问（签发留痕，unify-gateway G3）。 */
@Mapper
public interface AgentTokenAuditMapper {

    @Insert("INSERT INTO t_agent_token_audit (agent_id, scopes, ttl_minutes, trace_id) "
            + "VALUES (#{agentId}, #{scopes}, #{ttlMinutes}, #{traceId})")
    int insert(@Param("agentId") String agentId,
               @Param("scopes") String scopes,
               @Param("ttlMinutes") int ttlMinutes,
               @Param("traceId") String traceId);

    /**
     * 被拒签发留痕（add-agent-scope-grant）。
     *
     * <p>拒绝同样要留痕：只记成功会让人以为「没人申请越权 scope」，
     * 而实际情况恰恰相反——审计的价值在于记录**被拒绝的尝试**。
     */
    @Insert("INSERT INTO t_agent_token_audit (agent_id, scopes, ttl_minutes, trace_id, "
            + "status, reject_reason) "
            + "VALUES (#{agentId}, #{scopes}, #{ttlMinutes}, #{traceId}, 'REJECTED', #{rejectReason})")
    int insertRejected(@Param("agentId") String agentId,
                       @Param("scopes") String scopes,
                       @Param("ttlMinutes") int ttlMinutes,
                       @Param("traceId") String traceId,
                       @Param("rejectReason") String rejectReason);
}
