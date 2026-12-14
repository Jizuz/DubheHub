package com.dubhehub.llmproxy.failover;

import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 上游故障分类器（封闭三分类表）。
 *
 * <p>移植自 YiBot {@code core/llm_errors.py}——保留其三条红线：
 * <ol>
 *   <li><b>429 恒 RETRYABLE</b>，不计入熔断计数（厂商限流不是模型故障，
 *       把它计入熔断会误伤健康模型）；</li>
 *   <li><b>未知异常恒 RETRYABLE</b>（保守：宁可多重试一次，绝不误切换）；</li>
 *   <li><b>仅 404/401/403 计 SWITCHABLE</b>（确定性失败，其余不切换）。</li>
 * </ol>
 *
 * <p>与 YiBot 的差异：那里分类时异常已被 LangChain 包装，判定精度受限；
 * 这里直面上游 HTTP 状态码，判定更准。
 */
@Component
public class FailureClassifier {

    /** 确定性可切换的状态码（熔断误切防线：仅此三类）。 */
    private static final int[] SWITCHABLE_CODES = {404, 401, 403};

    /** 业务错误特征（上下文超限 / 内容安全）。 */
    private static final String[] FATAL_MARKERS = {
            "context length",
            "context_length_exceeded",
            "maximum context",
            "content safety",
            "content filter",
            "content_filter",
    };

    /**
     * 按 HTTP 状态码与响应体特征分类。
     *
     * @param status         上游 HTTP 状态码（0 表示未拿到响应，如连接失败/超时）
     * @param responseBody   响应体（可空；用于识别业务错误特征）
     * @param transportError 传输层异常信息（可空）
     */
    public FailureKind classify(int status, String responseBody, String transportError) {
        String text = (responseBody == null ? "" : responseBody)
                .toLowerCase(Locale.ROOT);

        // 业务致命错误优先（上下文超限 / 内容安全）——换模型无意义
        for (String marker : FATAL_MARKERS) {
            if (text.contains(marker)) {
                return FailureKind.FATAL_BIZ;
            }
        }
        // 传输层失败（未拿到响应）→ 可重试
        if (status <= 0) {
            return FailureKind.RETRYABLE;
        }
        // 429 恒可重试，且不计入熔断
        if (status == 429) {
            return FailureKind.RETRYABLE;
        }
        // 确定性可切换：模型下线 / 鉴权 / 余额
        for (int code : SWITCHABLE_CODES) {
            if (status == code) {
                return FailureKind.SWITCHABLE;
            }
        }
        if (status >= 500) {
            return FailureKind.RETRYABLE;
        }
        if (status == 400) {
            // 已过 FATAL_MARKERS 判定 → 其余 400 视为请求构造问题（业务错误）
            return FailureKind.FATAL_BIZ;
        }
        // 其它 4xx：未知，按保守策略归为可重试
        return FailureKind.RETRYABLE;
    }

    /**
     * 该失败是否应计入熔断计数。
     *
     * <p>只有 SWITCHABLE（模型下线/鉴权/余额）计入——瞬时抖动与业务错误不计入，
     * 否则一次上游网络抖动就会把健康模型熔断掉。
     */
    public boolean countsTowardCircuit(FailureKind kind) {
        return kind == FailureKind.SWITCHABLE;
    }
}
