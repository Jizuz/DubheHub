package com.dubhehub.agentgateway.authz;

import java.util.List;

/**
 * scope 三段匹配（design §4.2）：{domain}:{resource_id}:{action}，
 * 仅 resource_id 段支持声明式 `*` 通配（来自策略元数据，非代码硬编码）。
 */
final class ScopeMatcher {

    private ScopeMatcher() {
    }

    /** 期望 scope 是否被任一策略 pattern 命中。 */
    static boolean anyMatch(List<String> patterns, String expectedScope) {
        for (String pattern : patterns) {
            if (matches(pattern, expectedScope)) {
                return true;
            }
        }
        return false;
    }

    static boolean matches(String pattern, String expectedScope) {
        if (pattern == null || expectedScope == null) {
            return false;
        }
        String[] p = pattern.split(":", -1);
        String[] e = expectedScope.split(":", -1);
        if (p.length != 3 || e.length != 3) {
            return false;
        }
        // domain / action 必须精确；仅 resource_id 段允许 pattern 为 *
        return p[0].equals(e[0]) && p[2].equals(e[2])
                && ("*".equals(p[1]) || p[1].equals(e[1]));
    }
}
