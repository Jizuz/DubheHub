package com.dubhehub.agentgateway.metering;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MeteringController 集成测试（unify-gateway：Token 用量上报接收）：
 * POST /internal/metering/report 同日同源幂等累加（uk_uid_date_source），
 * 重复上报 tokens 累计、始终单行；参数非法 400。
 */
@SpringBootTest(properties = {
        // /internal/* 的内部令牌校验：测试置空（= 开发模式不校验），否则全部被拦成 401
        "internal.access.token="
})
@AutoConfigureMockMvc
class MeteringControllerTest {

    private static final String UID = "unit-metering-uid";
    private static final String DATE = "2026-11-20";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM t_metering_report WHERE uid = ?", UID);
    }

    private void report(long tokens) throws Exception {
        mvc.perform(post("/internal/metering/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uid\":\"" + UID + "\",\"date\":\"" + DATE
                                + "\",\"tokens\":" + tokens + ",\"source\":\"yibot\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    void firstReportInsertsRow() throws Exception {
        report(100);
        assertEquals(100L, tokens());
        assertEquals(1, rowCount());
    }

    @Test
    void repeatedReportAccumulatesSingleRow() throws Exception {
        report(100);
        report(250);
        assertEquals(350L, tokens(), "同日同源上报应幂等累加");
        assertEquals(1, rowCount(), "重复上报不得产生第二行");
    }

    @Test
    void differentSourceKeepsOwnRow() throws Exception {
        report(100);
        mvc.perform(post("/internal/metering/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uid\":\"" + UID + "\",\"date\":\"" + DATE
                                + "\",\"tokens\":50,\"source\":\"script\"}"))
                .andExpect(status().isOk());
        assertEquals(2, rowCount(), "不同来源分行的隔离语义");
    }

    @Test
    void missingUidRejected() throws Exception {
        mvc.perform(post("/internal/metering/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"" + DATE + "\",\"tokens\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void negativeTokensRejected() throws Exception {
        mvc.perform(post("/internal/metering/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uid\":\"" + UID + "\",\"date\":\"" + DATE
                                + "\",\"tokens\":-1}"))
                .andExpect(status().isBadRequest());
    }

    private long tokens() {
        Long v = jdbc.queryForObject(
                "SELECT tokens FROM t_metering_report WHERE uid = ? AND report_date = ? "
                        + "AND source = 'yibot'",
                Long.class, UID, java.sql.Date.valueOf(DATE));
        return v == null ? 0L : v;
    }

    private int rowCount() {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_metering_report WHERE uid = ?", Integer.class, UID);
        return c == null ? 0 : c;
    }
}
