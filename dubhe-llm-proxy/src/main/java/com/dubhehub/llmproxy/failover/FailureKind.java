package com.dubhehub.llmproxy.failover;

/**
 * 上游故障分类（移植自 YiBot {@code core/llm_errors.py} 的三分类封闭表）。
 *
 * <p>分类表是封闭的——本表之外无散落判断，避免各调用点自造标准。
 */
public enum FailureKind {

    /**
     * 可重试（瞬时）：429 / 5xx / 连接失败 / 超时。
     * 动作：同候选退避重试；预算耗尽再换候选。
     */
    RETRYABLE,

    /**
     * 可切换（确定性失败）：404 模型不存在 / 401 鉴权 / 403 余额。
     * 动作：<b>立即换下一候选</b>，不在原候选重试（重试无意义）。
     */
    SWITCHABLE,

    /**
     * 业务致命错误：上下文超限 / 内容安全过滤。
     * 动作：不重试、不切换，原样穿透给调用方（换模型同样无意义）。
     */
    FATAL_BIZ
}
