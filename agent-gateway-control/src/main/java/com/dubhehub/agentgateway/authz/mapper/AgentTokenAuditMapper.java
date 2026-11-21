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
}
