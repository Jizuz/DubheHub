package com.dubhehub.agentgateway.audit;

import java.util.regex.Pattern;

/**
 * 审计内容安全（audit-S5）：落库前擦洗敏感明文——
 * 身份证号、API Key / Bearer 凭证样式 → [REDACTED]。
 * 深度防御：正常链路审计只含元数据，此处兜底异常埋点。
 */
final class AuditScrubber {

    private static final Pattern ID_NUMBER =
            Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");

    private static final Pattern API_KEY =
            Pattern.compile("(?i)(sk|pk|ak)-[a-z0-9-]{8,}");

    private static final Pattern BEARER =
            Pattern.compile("(?i)bearer\\s+[a-z0-9._-]{8,}");

    static final String REDACTED = "[REDACTED]";

    private AuditScrubber() {
    }

    static String scrub(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String scrubbed = BEARER.matcher(value).replaceAll(REDACTED);
        scrubbed = API_KEY.matcher(scrubbed).replaceAll(REDACTED);
        return ID_NUMBER.matcher(scrubbed).replaceAll(REDACTED);
    }
}
