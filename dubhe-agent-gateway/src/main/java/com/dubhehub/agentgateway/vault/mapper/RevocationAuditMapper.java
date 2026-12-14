package com.dubhehub.agentgateway.vault.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Map;

/**
 * 吊销审计告警（credential-vault-S6）：
 * 链式哈希完整实现归组 4（audit），此处仅保证事件必须落库且签名可校验。
 */
@Mapper
public interface RevocationAuditMapper {

    /** 同分片上一条（hash/seq），无则空 Map（视为创世）。 */
    @Select("SELECT hash_sign AS hashSign, seq FROM t_audit_log "
            + "WHERE shard_id = #{shardId} ORDER BY seq DESC LIMIT 1")
    Map<String, Object> lastOfShard(@Param("shardId") String shardId);

    @Insert("INSERT INTO t_audit_log (trace_id, subject_type, subject_id, "
            + "mcp_id, resource_id, operate_type, result, error_msg, "
            + "hash_sign, prev_hash, shard_id, seq) VALUES ("
            + "#{traceId}, 'credential', #{subjectId}, #{mcpId}, #{resourceId}, "
            + "'mcp_call', 0, #{errorMsg}, #{hashSign}, #{prevHash}, "
            + "#{shardId}, #{seq})")
    int insertAlert(@Param("traceId") String traceId,
                    @Param("subjectId") String subjectId,
                    @Param("mcpId") String mcpId,
                    @Param("resourceId") String resourceId,
                    @Param("errorMsg") String errorMsg,
                    @Param("hashSign") String hashSign,
                    @Param("prevHash") String prevHash,
                    @Param("shardId") String shardId,
                    @Param("seq") long seq);
}
