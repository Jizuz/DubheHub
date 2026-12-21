package com.dubhehub.agentgateway.vault;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * vault 模块装配：开发环境默认 LocalDevKms；生产以云 KMS 适配器替换此 bean。
 *
 * CMK 种子安全（硬编码默认密钥修复）：
 * 未显式配置 agent-gateway.kms.local-cmk-seed 时使用进程内随机 CMK，
 * 源码不再蕴含可用密钥材料——代价是重启后既有凭证不可解密（WARN 告警，
 * 开发/测试可接受）。生产必须显式配置强随机种子，或替换为云 KMS 适配器。
 */
@Configuration
public class VaultConfig {

    private static final Logger log = LoggerFactory.getLogger(VaultConfig.class);

    @Bean
    public KmsClient kmsClient(
            @Value("${agent-gateway.kms.local-cmk-id:local-cmk-dev-1}") String cmkId,
            @Value("${agent-gateway.kms.local-cmk-seed:}") String cmkSeed) {
        byte[] seed;
        if (cmkSeed == null || cmkSeed.isBlank()) {
            log.warn("agent-gateway.kms.local-cmk-seed 未配置：使用进程内随机 CMK"
                    + "（仅限开发/测试；重启后既有凭证不可解密。"
                    + "生产必须显式配置强随机种子或替换云 KMS 适配器）");
            seed = new byte[32];
            new SecureRandom().nextBytes(seed);
        } else {
            seed = cmkSeed.getBytes(StandardCharsets.UTF_8);
        }
        return new LocalDevKms(cmkId, seed);
    }
}

