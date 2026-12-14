package com.dubhehub.agentgateway;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Agent 网关统一控制面（dubhe-agent-gateway）。
 *
 * <p>仅内网服务：Agent 主体/MCP 集市管理、信封加密凭证托管、权限中心、
 * 审计写入、流量策略与 etcd 配置推送；LLM 治理域（模型注册/候选链、
 * 用量账本、llm 策略下发，包路径 com.dubhehub.agentgateway.llm）同为
 * 本控制面产品域，产品域以包路径分界，跨域仅审计一处进程内依赖。
 * 禁止承接外网 SSE 流量。</p>
 */
@SpringBootApplication
@MapperScan("com.dubhehub.agentgateway.**.mapper")
public class AgentGatewayControlApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentGatewayControlApplication.class, args);
        System.out.println(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + " Agent Gateway server started!");
    }
}
