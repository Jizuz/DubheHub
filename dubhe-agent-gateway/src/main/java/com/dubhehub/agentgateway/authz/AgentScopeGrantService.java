package com.dubhehub.agentgateway.authz;

import com.dubhehub.agentgateway.authz.mapper.AgentScopeGrantMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Agent 级 scope 授权服务（add-agent-scope-grant）。
 *
 * <p><b>存在的理由</b>：agent-token 签发端点此前只校验 scopes 非空，
 * 实际是「要什么给什么」——内部服务只要能访问该端点，就能签出
 * {@code kb:*:write} 这类高权限令牌。授权补到签发侧之后，
 * 「授予某个 Agent 知识库写权限」才成为一次可登记、可撤销、可审计的显式动作。
 *
 * <p><b>判定复用既有 {@link ScopeMatcher}</b>：授权模式是 pattern 侧，
 * 申请 scope 是 expected 侧——domain/action 精确，resource_id 允许整体 {@code *}。
 * 因此「窄授权不得授权通配 scope」（{@code kb:hr:write} 不放行 {@code kb:*:write}），
 * 否则等于把授权放大。
 */
@Service
public class AgentScopeGrantService {

    private static final Logger log = LoggerFactory.getLogger(AgentScopeGrantService.class);

    private final AgentScopeGrantMapper mapper;

    public AgentScopeGrantService(AgentScopeGrantMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 登记授权（幂等：同一 agent + 同一模式重复登记命中同一行）。
     *
     * @param agentId     被授权 Agent
     * @param scopePattern 授权模式
     * @param remark      授权说明
     * @param creator     登记人
     * @return 授权行 ID
     */
    public long grant(String agentId, String scopePattern, String remark, String creator) {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId 必填");
        }
        validatePattern(scopePattern);
        String pattern = scopePattern.trim();
        String agent = agentId.trim();

        int revived = mapper.reactivate(agent, pattern, remark, creator);
        if (revived == 0) {
            try {
                mapper.insert(agent, pattern, remark, creator);
            } catch (DuplicateKeyException e) {
                // 并发登记：另一方已插入，复用同一行（唯一键保证不产生第二行）
                log.info("[ScopeGrant] 并发登记命中既有行 agentId={} pattern={}", agent, pattern);
            }
        }
        Long id = mapper.findId(agent, pattern);
        if (id == null) {
            throw new IllegalStateException("授权登记失败: agentId=" + agent + " pattern=" + pattern);
        }
        log.info("[ScopeGrant] 授权登记 agentId={} pattern={} id={}", agent, pattern, id);
        return id;
    }

    /**
     * 撤销授权（幂等；软删保留痕迹）。
     *
     * @param id 授权行 ID
     * @return true 表示本次确实撤销了一行
     */
    public boolean revoke(long id) {
        boolean revoked = mapper.softDeleteById(id) > 0;
        log.info("[ScopeGrant] 授权撤销 id={} revoked={}", id, revoked);
        return revoked;
    }

    /**
     * 查询某 agent 的授权行。
     */
    public List<Map<String, Object>> list(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        return mapper.listByAgent(agentId.trim());
    }

    /**
     * 该 agent 是否被授权获得指定 scope。
     */
    public boolean isGranted(String agentId, String scope) {
        if (agentId == null || agentId.isBlank() || scope == null || scope.isBlank()) {
            return false;
        }
        List<String> patterns = mapper.findActivePatterns(agentId.trim());
        if (patterns.isEmpty()) {
            return false;
        }
        return ScopeMatcher.anyMatch(patterns, scope.trim());
    }

    /**
     * 找出未被授权的 scope 列表（为空表示全部已授权）。
     */
    public List<String> findUngranted(String agentId, List<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }
        List<String> missed = new ArrayList<>();
        for (String scope : scopes) {
            if (!isGranted(agentId, scope)) {
                missed.add(scope);
            }
        }
        return missed;
    }

    /**
     * 校验授权模式为三段语法。
     *
     * <p>resource_id 段可为整体 {@code *}；不支持部分通配（如 {@code kb:hr*}:write）
     * ——那类写法在数据面同样不成立，放进来只会制造「以为授权了其实没有」的错觉。
     */
    static void validatePattern(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("scopePattern 必填");
        }
        String[] segments = pattern.trim().split(":", -1);
        if (segments.length != 3
                || segments[0].isBlank() || segments[1].isBlank() || segments[2].isBlank()) {
            throw new IllegalArgumentException(
                    "scopePattern 必须是 {domain}:{resource_id}:{action} 三段: " + pattern);
        }
    }
}
