package com.dubhehub.agentgateway.vault;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 日志明文擦洗兜底（credential-vault-S3）：任何代码路径意外将凭证形态内容
 * 打入日志时，在输出层抹除为 ***。基于形态正则，不持有、不缓存任何明文。
 */
public class CredentialLogScrubber extends MessageConverter {

    private static final List<Pattern> CREDENTIAL_PATTERNS = List.of(
            // API key 形态：sk- / ghp_ / gho_ / github_pat_ / xoxb- / xoxp- / AKIA 前缀
            Pattern.compile("\\b(?:sk|rk)-[A-Za-z0-9_\\-]{6,}\\b"),
            Pattern.compile("\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{16,}\\b"),
            Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{16,}\\b"),
            Pattern.compile("\\bxox[bpars]-[A-Za-z0-9\\-]{10,}\\b"),
            Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            // 授权头形态：Bearer / token 后跟长串
            Pattern.compile("(?i)(bearer|token)\\s+[A-Za-z0-9_\\-.:/+]{8,}"),
            // 键值形态：secret/password/apiKey 等键的长值
            Pattern.compile(
                    "(?i)[\"']?(secret|secret_key|password|passwd|api_key|apikey)"
                            + "[\"']?\\s*[:=]\\s*[\"']?[A-Za-z0-9_\\-.:/+]{8,}"));

    private static final String MASK = "***";

    @Override
    public String convert(ILoggingEvent event) {
        return scrub(super.convert(event));
    }

    /** 依形态正则抹除凭证内容；不匹配原文返回。 */
    public static String scrub(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        String result = message;
        for (Pattern pattern : CREDENTIAL_PATTERNS) {
            result = pattern.matcher(result).replaceAll(MASK);
        }
        return result;
    }
}
