package com.dubhehub.agentgateway;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Agent 网关控制面（agent-gateway-control）。
 *
 * <p>仅内网服务：Agent 主体/MCP 集市管理、信封加密凭证托管、权限中心、
 * 审计写入、流量策略与 etcd 配置推送。禁止承接外网 SSE 流量。</p>
 */
@SpringBootApplication
@MapperScan("com.dubhehub.agentgateway.**.mapper")
public class AgentGatewayControlApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentGatewayControlApplication.class, args);
        System.out.println(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + " Agent Gateway server started!");
    }
}
