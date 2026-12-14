package com.dubhehub.agentgateway.authz.sql;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/agent/sql")
@RequiredArgsConstructor
public class SqlAnalyzeController {

    private final JdbcTemplate jdbcTemplate;

    // 简单拦截高危关键字（本地调试够用）
    private static final Pattern FORBIDDEN_PATTERN = Pattern.compile(
            "\\b(drop|alter|truncate|delete|update|create|grant|rename)\\b",
            Pattern.CASE_INSENSITIVE
    );

    @PostMapping("/explain")
    public SqlExplainResp explain(@RequestBody SqlExplainReq req) {
        String rawSql = req.getSql().trim();

        // 校验1：必须以select开头
        if (!rawSql.toLowerCase().startsWith("select")) {
            return SqlExplainResp.fail("仅支持 SELECT 语句，不支持 DML/DDL");
        }
        // 校验2：高危关键词拦截
        if (FORBIDDEN_PATTERN.matcher(rawSql).find()) {
            return SqlExplainResp.fail("SQL包含禁止操作关键字：drop/alter/truncate/delete/update等");
        }

        String explainSql = "EXPLAIN " + rawSql;
        List<Map<String, Object>> planRows;
        try {
            planRows = jdbcTemplate.queryForList(explainSql);
        } catch (Exception e) {
            return SqlExplainResp.fail("执行explain异常：" + e.getMessage());
        }

        // 自动识别风险
        List<String> warnings = new ArrayList<>();
        for (Map<String, Object> row : planRows) {
            String type = String.valueOf(row.get("type"));
            String extra = String.valueOf(row.get("Extra"));

            if ("ALL".equals(type)) {
                warnings.add("⚠️ type=ALL，全表扫描，缺少合适索引");
            }
            if (extra != null && extra.contains("Using filesort")) {
                warnings.add("⚠️ Using filesort，文件排序，需要优化排序索引");
            }
            if (extra != null && extra.contains("Using temporary")) {
                warnings.add("⚠️ Using temporary，使用临时表，性能较差");
            }
            if ("null".equalsIgnoreCase(String.valueOf(row.get("key")))) {
                warnings.add("⚠️ key=null，没有使用任何索引");
            }
        }

        return SqlExplainResp.ok(planRows, warnings);
    }
}