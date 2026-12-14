package com.dubhehub.agentgateway.registry;

import com.dubhehub.agentgateway.registry.entity.McpToolEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * tasks 1.2（红）：工具注册接口。
 * 非法元数据注册必须被拒绝且零入库（registry-S1/S2）；
 * 合法注册入库；重复注册幂等（uk_mcp_tool 冲突转更新或明确报错，不允许双行）。
 */
@SpringBootTest
class ToolRegistryServiceTest {

    private static final String MCP_ID = "mcp-ehr-test";
    private static final String TOOL = "query_record";
    private static final String SCHEMA =
            "{\"type\":\"object\",\"properties\":{"
                    + "\"recordId\":{\"type\":\"string\"},"
                    + "\"timeRange\":{\"type\":\"string\"}}}";

    @Autowired
    private ToolRegistryService service;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanOwnedRows() {
        jdbc.update("DELETE FROM t_mcp_tool WHERE mcp_id = ?", MCP_ID);
    }

    private McpToolEntity tool(String requiredScopes) {
        McpToolEntity entity = new McpToolEntity();
        entity.setMcpId(MCP_ID);
        entity.setToolName(TOOL);
        entity.setInputSchema(SCHEMA);
        entity.setRequiredScopes(requiredScopes);
        entity.setOwnerParam("recordId");
        entity.setReadWriteTag(1);
        entity.setStatus(1);
        return entity;
    }

    private int countRows() {
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_mcp_tool WHERE mcp_id = ? AND tool_name = ?",
                Integer.class, MCP_ID, TOOL);
        return cnt == null ? 0 : cnt;
    }

    @Test
    void rejectInvalidScopeTemplateAndPersistNothing() {
        assertThrows(IllegalArgumentException.class,
                () -> service.registerTool(tool("ehr:read")));
        assertEquals(0, countRows(), "非法注册不得写入任何记录");
    }

    @Test
    void rejectOwnerParamMismatchAndPersistNothing() {
        McpToolEntity bad = tool("ehr:{owner}:read");
        bad.setOwnerParam("patientNo");
        assertThrows(IllegalArgumentException.class,
                () -> service.registerTool(bad));
        assertEquals(0, countRows(), "owner_param 不一致的注册不得写入任何记录");
    }

    @Test
    void registerValidToolPersistsExactlyOneRow() {
        service.registerTool(tool("ehr:{owner}:read"));
        assertEquals(1, countRows());
    }

    @Test
    void duplicateRegisterNeverProducesTwoRows() {
        service.registerTool(tool("ehr:{owner}:read"));
        // 第二次注册同 (mcp_id, tool_name)：幂等更新或明确冲突异常均可，但绝不允许双行
        try {
            service.registerTool(tool("ehr:{owner}:read"));
        } catch (DuplicateKeyException ignored) {
            // 明确冲突异常是可接受语义
        }
        assertEquals(1, countRows(), "重复注册不得产生第二行");
    }
}
