package com.dubhehub.agentgateway.llm.db;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表结构一致性静态校验（无需数据库）：断言 Mapper 的 SQL 引用的表与列
 * 都在 Flyway 迁移脚本中定义。
 *
 * <p>动机：Mapper 引用了不存在的列时，<b>编译通过、启动通过、直到运行期
 * 访问该字段才报错</b>——而生产环境的库通常由迁移脚本自动建表，
 * 「代码与迁移脚本不同步」是最容易被漏掉的缺陷类型。
 *
 * <p>本测试以静态方式比对两者，<b>不依赖 MySQL</b>，因此在无库环境
 * （CI 精简镜像、开发者本机未起库）也能持续生效。
 *
 * <p>解析策略（按语句类型分别取列清单，避免漏检）：
 * <ul>
 *   <li>{@code SELECT a, b FROM t} → 列清单取 SELECT 与 FROM 之间；</li>
 *   <li>{@code INSERT INTO t (a, b) VALUES (...)} → 列清单取表名后的括号内；</li>
 *   <li>{@code UPDATE t SET a = ..., b = ... WHERE ...} → 列清单取 SET 段左值。</li>
 * </ul>
 */
class LlmSchemaContractTest {

    private static final Path MIGRATION =
            Paths.get("src", "main", "resources", "db", "migration",
                    "V4__llm_init.sql");
    private static final Path MAPPER_DIR =
            Paths.get("src", "main", "java", "com", "dubhehub", "agentgateway", "llm");

    @Test
    void migrationDefinesExpectedTables() throws Exception {
        Map<String, Set<String>> schema = parseSchema();
        for (String table : List.of("t_llm_model", "t_llm_candidate",
                "t_llm_price", "t_llm_usage")) {
            assertTrue(schema.containsKey(table),
                    "迁移脚本缺少表 " + table + "，现有: " + schema.keySet());
        }
    }

    @Test
    void mappersOnlyReferenceColumnsDefinedByMigration() throws Exception {
        Map<String, Set<String>> schema = parseSchema();
        List<Path> mappers;
        try (var stream = Files.walk(MAPPER_DIR)) {
            mappers = stream.filter(p -> p.toString().endsWith("Mapper.java"))
                    .toList();
        }
        assertTrue(!mappers.isEmpty(), "未找到 Mapper 源文件");

        List<String> problems = new ArrayList<>();
        int checked = 0;
        for (Path mapper : mappers) {
            String source = Files.readString(mapper);
            for (String sql : extractSql(source)) {
                for (String[] stmt : splitStatements(sql)) {
                    String lower = stmt[0].toLowerCase(Locale.ROOT);
                    for (Map.Entry<String, Set<String>> entry : schema.entrySet()) {
                        String table = entry.getKey();
                        if (!lower.contains(table)) {
                            continue;
                        }
                        for (String col : referencedColumns(lower, table)) {
                            checked++;
                            if (!entry.getValue().contains(col)) {
                                problems.add(mapper.getFileName() + ": 列 '" + col
                                        + "' 不在表 " + table + " 的迁移定义中");
                            }
                        }
                    }
                }
            }
        }
        assertTrue(checked > 0,
                "未解析到任何列引用——校验逻辑本身可能失效（须防假通过）");
        assertTrue(problems.isEmpty(),
                "Mapper SQL 与迁移脚本不一致:\n" + String.join("\n", problems));
    }

    // ---------- DDL 解析 ----------

    private static Map<String, Set<String>> parseSchema() throws Exception {
        assertTrue(Files.exists(MIGRATION),
                "迁移脚本必须存在: " + MIGRATION.toAbsolutePath());
        String ddl = Files.readString(MIGRATION);
        Map<String, Set<String>> schema = new LinkedHashMap<>();

        Pattern create = Pattern.compile(
                "CREATE TABLE IF NOT EXISTS\\s+(\\w+)\\s*\\((.*?)\\n\\)",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        Matcher cm = create.matcher(ddl);
        while (cm.find()) {
            String table = cm.group(1).toLowerCase(Locale.ROOT);
            Set<String> columns = new LinkedHashSet<>();
            for (String line : cm.group(2).split("\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")
                        || trimmed.startsWith("PRIMARY KEY")
                        || trimmed.startsWith("UNIQUE KEY")
                        || trimmed.startsWith("KEY ")
                        || trimmed.startsWith("INDEX ")) {
                    continue;
                }
                String name = trimmed.split("[\\s(,]+")[0];
                if (!name.isBlank() && !name.equalsIgnoreCase("constraint")) {
                    columns.add(name.toLowerCase(Locale.ROOT));
                }
            }
            schema.put(table, columns);
        }
        return schema;
    }

    // ---------- Mapper SQL 提取 ----------

    private static List<String> extractSql(String source) {
        List<String> sql = new ArrayList<>();
        Pattern ann = Pattern.compile(
                "@(?:Select|Insert|Update)\\(\\s*(\"[^\"]*\"(?:\\s*\\+\\s*\"[^\"]*\")*)",
                Pattern.DOTALL);
        Matcher m = ann.matcher(source);
        while (m.find()) {
            StringBuilder sb = new StringBuilder();
            Matcher part = Pattern.compile("\"([^\"]*)\"")
                    .matcher(m.group(1));
            while (part.find()) {
                sb.append(part.group(1));
            }
            sql.add(sb.toString());
        }
        return sql;
    }

    /** 按分号拆分多条语句。 */
    private static List<String[]> splitStatements(String sql) {
        List<String[]> out = new ArrayList<>();
        for (String stmt : sql.split(";")) {
            String s = stmt.trim();
            if (!s.isEmpty()) {
                out.add(new String[]{s});
            }
        }
        return out;
    }

    /**
     * 提取一条语句中引用的列名（按语句类型分别取列清单）。
     */
    private static Set<String> referencedColumns(String sql, String table) {
        Set<String> cols = new LinkedHashSet<>();

        // SELECT a, b FROM t
        Matcher sel = Pattern.compile(
                "select\\s+(.*?)\\s+from\\s+" + Pattern.quote(table),
                Pattern.DOTALL).matcher(sql);
        if (sel.find()) {
            collectIdentifiers(sel.group(1), cols);
        }

        // INSERT INTO t (a, b, COALESCE(#{x},1)) VALUES (...)
        // 列清单用括号配平扫描提取（正则的惰性匹配会被函数调用里的 ')' 提前截断）。
        String afterInto = null;
        Matcher into = Pattern.compile(
                "insert\\s+into\\s+" + Pattern.quote(table) + "\\s*\\(",
                Pattern.DOTALL).matcher(sql);
        if (into.find()) {
            afterInto = sql.substring(into.end());
        }
        if (afterInto != null) {
            String columnList = balancedGroup(afterInto);
            if (columnList != null) {
                collectIdentifiers(columnList, cols);
            }
        }

        // UPDATE t SET a = ..., b = ... WHERE ...
        Matcher upd = Pattern.compile(
                "update\\s+" + Pattern.quote(table) + "\\s+set\\s+(.*?)(?:\\s+where|$)",
                Pattern.DOTALL).matcher(sql);
        if (upd.find()) {
            Matcher assign = Pattern.compile("([a-z_][a-z0-9_]*)\\s*=")
                    .matcher(upd.group(1));
            while (assign.find()) {
                cols.add(assign.group(1));
            }
        }

        cols.removeIf(c -> RESERVED.contains(c));
        return cols;
    }

    /** 从片段中提取标识符（排除参数占位与函数名）。 */
    private static void collectIdentifiers(String fragment, Set<String> out) {
        for (String part : splitTopLevel(fragment)) {
            String p = part.trim();
            if (p.isEmpty() || p.startsWith("#{") || p.startsWith("?")) {
                continue;
            }
            // 函数调用项（如 COALESCE(#{status}, 1)）整体跳过——
            // 其中的标识符是函数名而非列名。
            if (p.contains("(")) {
                continue;
            }
            // 只取首段标识符（排除 "a = b" 形式）
            String id = p.split("[\\s=]")[0].trim();
            if (!id.isEmpty() && id.matches("[a-z_][a-z0-9_]*")) {
                out.add(id);
            }
        }
    }

    /**
     * 取开头的第一个括号配平分组内容（不含外层括号）。
     * 用于 INSERT 列清单提取——函数调用内的 ')' 不会提前截断。
     *
     * @return 括号内内容；未配平时返回 null
     */
    private static String balancedGroup(String s) {
        int depth = 1;
        StringBuilder cur = new StringBuilder();
        for (char ch : s.toCharArray()) {
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return cur.toString();
                }
            }
            cur.append(ch);
        }
        return null;
    }

    /** 按顶层逗号切分（忽略括号内的逗号，如 COALESCE(a, b)）。 */
    private static List<String> splitTopLevel(String fragment) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char ch : fragment.toCharArray()) {
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
            }
            if (ch == ',' && depth == 0) {
                parts.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0) {
            parts.add(cur.toString());
        }
        return parts;
    }

    /** SQL 关键字与函数名（不出现在列清单里）。 */
    private static final Set<String> RESERVED = Set.of(
            "select", "from", "where", "and", "or", "not", "null", "as",
            "on", "in", "is", "limit", "order", "by", "desc", "asc",
            "coalesce", "count", "delete", "update", "insert", "into",
            "values", "set", "distinct", "case", "when", "then", "else",
            "end", "like", "between", "exists");
}
