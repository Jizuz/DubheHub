package com.dubhehub.agentgateway.authz;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** L2 高危写在线裁决（内网接口，外网隔离见组 5）。 */
@RestController
@RequestMapping("/internal/authz")
public class AuthzCheckController {

    private final AuthzCheckService service;

    public AuthzCheckController(AuthzCheckService service) {
        this.service = service;
    }

    @PostMapping("/check")
    public AuthzCheckResponse check(@Valid @RequestBody AuthzCheckRequest request) {
        return service.check(request);
    }
}
