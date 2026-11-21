package com.dubhehub.agentgateway.authz;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/** L2 在线裁决请求（design §4.2：agentId/mcpId/toolName/subject/expectedScopes/traceId）。 */
public record AuthzCheckRequest(
        @NotBlank(message = "agentId 必填") String agentId,
        @NotBlank(message = "mcpId 必填") String mcpId,
        @NotBlank(message = "toolName 必填") String toolName,
        Subject subject,
        @NotEmpty(message = "expectedScopes 必填") List<String> expectedScopes,
        String traceId) {

    /** 裁决主体：id + Token scopes claims（信任根，网关不解释业务语义）。 */
    public record Subject(String id, List<String> scopes) {
    }

    @jakarta.validation.constraints.AssertTrue(message = "subject 必填")
    private boolean isSubjectPresent() {
        return subject != null && subject.scopes() != null;
    }
}
