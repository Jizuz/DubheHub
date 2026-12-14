package com.dubhehub.llmproxy.redis;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨语言限流脚本一致性校验：llm-proxy 的 Redis 脚本与既有 Lua 版
 * （{@code gateway-plugins/src/gov_ratelimit_redis.lua}）在 RPM 场景
 * （need=1）下必须<b>逐语句等价</b>。
 *
 * <p>为什么需要这个测试：两端各有一份 Lua 脚本——Java 侧在资源文件里、
 * Lua 侧内嵌在 .lua 源码里。<b>它们之间没有编译期约束</b>，任一侧单独修改
 * 都会导致「网关限流口径」与「模型限流口径」不一致，而这类漂移<b>不会报错</b>
 * ——只表现为两个系统的限流行为微妙不同，极难排查。
 *
 * <p>本测试逐项比对关键语句，确保「同源」这一承诺可验证。
 */
class RatelimitScriptParityTest {

    private static final Path LUA_SCRIPT_SOURCE =
            Paths.get("..", "gateway-plugins", "src", "gov_ratelimit_redis.lua");
    private static final Path JAVA_SCRIPT_RESOURCE =
            Paths.get("src", "main", "resources", "redis", "ratelimit.lua");

    /** 关键语义片段：两版脚本都必须包含（顺序敏感的部分另行比对）。 */
    private static final String[] REQUIRED_FRAGMENTS = {
            "local key = KEYS[1]",
            "local rate, burst, now = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])",
            "redis.call('HGET', key, 't')",
            "redis.call('HGET', key, 'l')",
            "tokens = math.min(burst, tokens + elapsed * rate)",
            "local allowed = tokens >= need",
            "tokens = tokens - need",
            "retry_after = math.max(1, math.ceil((need - tokens) / rate))",
            "redis.call('HSET', key, 't', tokens, 'l', last)",
            "redis.call('EXPIRE', key, math.ceil(2 * burst / rate) + 1)",
            "return { allowed and 1 or 0, retry_after }",
    };

    @Test
    void bothScriptsExist() throws Exception {
        assertTrue(Files.exists(LUA_SCRIPT_SOURCE),
                "既有 Lua 脚本必须存在: " + LUA_SCRIPT_SOURCE.toAbsolutePath());
        assertTrue(Files.exists(JAVA_SCRIPT_RESOURCE),
                "Java 侧脚本资源必须存在: " + JAVA_SCRIPT_RESOURCE.toAbsolutePath());
    }

    @Test
    void javaScriptContainsAllKeyFragments() throws Exception {
        String javaScript = stripComments(
                Files.readString(JAVA_SCRIPT_RESOURCE, StandardCharsets.UTF_8));
        for (String fragment : REQUIRED_FRAGMENTS) {
            assertTrue(javaScript.contains(fragment),
                    "Java 侧脚本缺少关键语义片段: " + fragment);
        }
    }

    @Test
    void luaEmbeddedScriptContainsAllKeyFragments() throws Exception {
        String source = Files.readString(LUA_SCRIPT_SOURCE, StandardCharsets.UTF_8);
        String luaScript = stripComments(extractEmbeddedScript(source));
        assertTrue(luaScript != null && !luaScript.isBlank(),
                "未能从 Lua 源文件中提取内嵌脚本");
        // 既有 Lua 版是单令牌语义（无 need 参数），此处按其原样比对
        for (String fragment : REQUIRED_FRAGMENTS) {
            if (fragment.contains("need")) {
                // Lua 版以常量 1 表达单令牌：允许字面量差异，但语义须一致
                String luaEquivalent = fragment
                        .replace("tokens >= need", "tokens >= 1")
                        .replace("tokens = tokens - need", "tokens = tokens - 1")
                        .replace("(need - tokens)", "(1 - tokens)");
                assertTrue(luaScript.contains(luaEquivalent),
                        "Lua 侧脚本缺少关键语义片段: " + luaEquivalent);
                continue;
            }
            assertTrue(luaScript.contains(fragment),
                    "Lua 侧脚本缺少关键语义片段: " + fragment);
        }
    }

    @Test
    void argLayoutAndKeyLayoutMatch() throws Exception {
        String source = Files.readString(LUA_SCRIPT_SOURCE, StandardCharsets.UTF_8);
        String luaScript = extractEmbeddedScript(source);
        String javaScript = Files.readString(JAVA_SCRIPT_RESOURCE, StandardCharsets.UTF_8);

        // KEYS/ARGV 布局必须一致（否则参数会串位）
        // 比对可执行语句：注释中的说明不计入
        String luaCode = stripComments(luaScript);
        String javaCode = stripComments(javaScript);
        assertEquals(countOccurrences(luaCode, "KEYS[1]"),
                countOccurrences(javaCode, "KEYS[1]"),
                "KEYS[1] 引用次数不一致");
        for (String arg : new String[]{"ARGV[1]", "ARGV[2]", "ARGV[3]"}) {
            assertEquals(countOccurrences(luaCode, arg),
                    countOccurrences(javaCode, arg),
                    arg + " 引用次数不一致");
        }
        // 桶结构字段名必须一致（跨实现共享同一 Redis key）
        for (String field : new String[]{"'t'", "'l'"}) {
            assertTrue(luaScript.contains(field), "Lua 侧缺桶字段 " + field);
            assertTrue(javaScript.contains(field), "Java 侧缺桶字段 " + field);
        }
    }

    @Test
    void expireFormulaMatches() throws Exception {
        String source = Files.readString(LUA_SCRIPT_SOURCE, StandardCharsets.UTF_8);
        String luaScript = extractEmbeddedScript(source);
        String javaScript = Files.readString(JAVA_SCRIPT_RESOURCE, StandardCharsets.UTF_8);
        String formula = "math.ceil(2 * burst / rate) + 1";
        assertTrue(luaScript.contains(formula), "Lua 侧 EXPIRE 公式不一致");
        assertTrue(javaScript.contains(formula), "Java 侧 EXPIRE 公式不一致");
    }

    /**
     * 剥离 Lua 单行注释（{@code --} 到行尾）——比对的是<b>可执行语句</b>，
     * 注释里对 KEYS/ARGV 的说明不应计入引用次数。
     */
    private static String stripComments(String script) {
        if (script == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String line : script.split("\n")) {
            int idx = line.indexOf("--");
            out.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        return out.toString();
    }

    /** 提取 Lua 源文件中 `local SCRIPT = [[ ... ]]` 的内容。 */
    private static String extractEmbeddedScript(String source) {
        Matcher m = Pattern.compile("local SCRIPT = \\[\\[(.*?)]]", Pattern.DOTALL)
                .matcher(source);
        return m.find() ? m.group(1) : null;
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(token, idx)) >= 0) {
            count++;
            idx += token.length();
        }
        return count;
    }
}
