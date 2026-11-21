package com.dubhehub.agentgateway.vault;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tasks 2.7（红）：明文不缓存不落日志（credential-vault-S3）。
 * 兜底日志擦洗：PatternLayout %scrubbedMsg 对凭证形态 token（sk-xxx、Bearer xxx）
 * 运行时抹除；进程日志文件按明文全文检索零命中。
 */
class PlaintextHygieneTest {

    private static final String LOG_FILE = "/tmp/agent-gw-credential-hygiene.log";
    private static final LoggerContext RENDER_CONTEXT = new LoggerContext();

    private PatternLayout scrubbedLayout() {
        PatternLayout layout = new PatternLayout();
        layout.setContext(RENDER_CONTEXT);
        layout.getInstanceConverterMap().put(
                "scrubbedMsg", CredentialLogScrubber.class.getName());
        layout.setPattern("%scrubbedMsg");
        layout.start();
        return layout;
    }

    private String render(PatternLayout layout, String message) {
        ch.qos.logback.classic.Logger logger =
                RENDER_CONTEXT.getLogger("render-probe");
        LoggingEvent event = new LoggingEvent(
                "com.dubhehub.agentgateway.vault.Fake", logger,
                ch.qos.logback.classic.Level.INFO, message, null, null);
        return layout.doLayout(event);
    }

    @Test
    void scrubberRemovesCredentialShapedTokens() {
        PatternLayout layout = scrubbedLayout();
        String rendered = render(layout,
                "leaked payload secret=sk-live-9f8e7d6c5b4a by operator");
        assertFalse(rendered.contains("sk-live-9f8e7d6c5b4a"),
                "sk- 形态凭证必须被抹除: " + rendered);
        assertTrue(rendered.contains("***"),
                "抹除后应以 *** 占位: " + rendered);
    }

    @Test
    void scrubberRemovesBearerTokens() {
        PatternLayout layout = scrubbedLayout();
        String rendered = render(layout,
                "upstream header Authorization: Bearer ghp_16C7e42F292c6912E7710c838347Ae178B4a");
        assertFalse(rendered.contains("ghp_16C7e42F292c6912E7710c838347Ae178B4a"),
                "Bearer 形态 token 必须被抹除: " + rendered);
    }

    @Test
    void scrubberKeepsNormalMessagesIntact() {
        PatternLayout layout = scrubbedLayout();
        String rendered = render(layout,
                "credential registered: credId=cred-1 keyVersion=1");
        assertTrue(rendered.contains("credId=cred-1"),
                "非凭证内容不得误伤: " + rendered);
    }

    @Test
    void processLogFileNeverContainsPlaintextCredential() throws IOException {
        // 以生产同款 layout 渲染日志行（含模拟意外泄漏），验证落盘内容零明文
        Path file = Path.of(LOG_FILE);
        Files.deleteIfExists(file);
        PatternLayout layout = scrubbedLayout();
        StringBuilder rendered = new StringBuilder();
        rendered.append(render(layout,
                "credential registered: credId=cred-1 keyVersion=1"));
        rendered.append(render(layout,
                "credential/get called: credId=cred-1 status=200"));
        rendered.append(render(layout,
                "danger path: secret=sk-live-9f8e7d6c5b4a"));
        Files.writeString(file, rendered, StandardCharsets.UTF_8);

        String all = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(all.contains("sk-live-9f8e7d6c5b4a"),
                "进程日志按明文检索必须零命中（credential-vault-S3）: " + all);
        assertTrue(all.contains("***"), "泄漏行应被抹除为 ***: " + all);
        assertTrue(all.contains("credId=cred-1"), "正常日志不得误伤: " + all);
    }
}
