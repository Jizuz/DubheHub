package com.dubhehub.agentgateway.vault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.charset.StandardCharsets;

/** vault 模块装配：开发环境默认 LocalDevKms；生产以云 KMS 适配器替换此 bean。 */
@Configuration
public class VaultConfig {

    @Bean
    public KmsClient kmsClient(
            @Value("${agent-gateway.kms.local-cmk-id:local-cmk-dev-1}") String cmkId,
            @Value("${agent-gateway.kms.local-cmk-seed:dubhe-hub-local-dev-cmk-seed}")
            String cmkSeed) {
        return new LocalDevKms(cmkId, cmkSeed.getBytes(StandardCharsets.UTF_8));
    }
}
