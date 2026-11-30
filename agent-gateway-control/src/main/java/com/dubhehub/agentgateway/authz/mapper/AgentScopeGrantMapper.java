package com.dubhehub.agentgateway.authz.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

/**
 * t_agent_scope_grant 数据访问（agent-token 签发的 scope 白名单）。
 *
 * <p>与 {@code t_authz_policy} 的边界：后者是**工具级** RBAC + 数据 scope pattern
 * （谁��能调哪个工具、能碰哪些资源），本表是**令牌级**授予（能拿到哪些 scope 的令牌）。
 */
@Mapper
public interface AgentScopeGrantMapper {

    /** 撤销后重新登记：复活既有行（幂等登记的第一步）。 */
    @Update("UPDATE t_agent_scope_grant SET status = 1, remark = #{remark}, "
            + "creator = #{creator} WHERE agent_id = #{agentId} AND scope_pattern = #{scopePattern}")
    int reactivate(@Param("agentId") String agentId,
                   @Param("scopePattern") String scopePattern,
                   @Param("remark") String remark,
                   @Param("creator") String creator);

    /** 新增授权行（登记的第二步；已存在时由唯一键拦截）。 */
    @Insert("INSERT INTO t_agent_scope_grant (agent_id, scope_pattern, remark, creator, status) "
            + "VALUES (#{agentId}, #{scopePattern}, #{remark}, #{creator}, 1)")
    int insert(@Param("agentId") String agentId,
               @Param("scopePattern") String scopePattern,
               @Param("remark") String remark,
               @Param("creator") String creator);

    /** 查授权行 ID（登记后回查，保证返回稳定标识）。 */
    @Select("SELECT id FROM t_agent_scope_grant WHERE agent_id = #{agentId} "
            + "AND scope_pattern = #{scopePattern}")
    Long findId(@Param("agentId") String agentId,
                @Param("scopePattern") String scopePattern);

    /** 某 agent 的生效授权模式（签发热路径的唯一查询）。 */
    @Select("SELECT scope_pattern FROM t_agent_scope_grant "
            + "WHERE agent_id = #{agentId} AND status = 1")
    List<String> findActivePatterns(@Param("agentId") String agentId);

    /** 某 agent 的全部授权行（含已撤销，按需查询）。 */
    @Select("SELECT id, agent_id, scope_pattern, remark, status, creator, create_time "
            + "FROM t_agent_scope_grant WHERE agent_id = #{agentId} ORDER BY id")
    List<Map<String, Object>> listByAgent(@Param("agentId") String agentId);

    /** 软删（保留痕迹）；仅生效行可撤销，幂等。 */
    @Update("UPDATE t_agent_scope_grant SET status = 0 WHERE id = #{id} AND status = 1")
    int softDeleteById(@Param("id") long id);
}
