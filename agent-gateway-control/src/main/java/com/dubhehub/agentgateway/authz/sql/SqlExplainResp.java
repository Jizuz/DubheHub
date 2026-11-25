package com.dubhehub.agentgateway.authz.sql;

import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class SqlExplainResp {

    private boolean success;
    private String msg;
    // explain 原始行数据
    private List<Map<String, Object>> plan;
    // 识别出来的风险提示
    private List<String> warnings;

    public static SqlExplainResp ok(List<Map<String, Object>> plan, List<String> warnings) {
        SqlExplainResp r = new SqlExplainResp();
        r.setSuccess(true);
        r.setMsg("success");
        r.setPlan(plan);
        r.setWarnings(warnings);
        return r;
    }
    public static SqlExplainResp fail(String msg) {
        SqlExplainResp r = new SqlExplainResp();
        r.setSuccess(false);
        r.setMsg(msg);
        return r;
    }

}
