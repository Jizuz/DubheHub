#!/bin/sh
# 组 11.1 端到端集成：注册 mock 上游 + agent-gateway 网关路由
# 前置：deploy/docker-compose.yml 环境已启动（apisix:19080/19180, etcd）
set -e
ADMIN=http://127.0.0.1:19180/apisix/admin
KEY=edd1c9f034335f136f87ad84b625c8f1

# ── mock MCP 上游：serverless 回显注入的凭证头 + 请求体 ──
curl -s -X PUT "$ADMIN/routes/1" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/mock/mcp/echo",
  "plugins": {
    "serverless-pre-function": {
      "phase": "access",
      "functions": [
        "return function(conf, ctx) ngx.req.read_body() local h = ngx.req.get_headers() local b = ngx.req.get_body_data() ngx.status = 200 ngx.say(\"{\\\"echo_token\\\":\\\"\" .. tostring(h[\"x-mcp-token\"]) .. \"\\\",\\\"upstream_saw\\\":true}\") ngx.exit(200) end"
      ]
    }
  }
}'

echo
# ── mock 慢上游：sleep 10s（供 S6 独立超时场景）──
curl -s -X PUT "$ADMIN/routes/9" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/mock/mcp/slow",
  "plugins": {
    "serverless-pre-function": {
      "phase": "access",
      "functions": [
        "return function(conf, ctx) ngx.sleep(10) ngx.status = 200 ngx.say(\"{\\\"slow\\\":true}\") ngx.exit(200) end"
      ]
    }
  }
}'

echo
# ── agent-gateway 网关路由：编排核心 + 内嵌策略/凭证（集成阶段桩）──
curl -s -X PUT "$ADMIN/routes/2" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/mcp*",
  "plugins": {
    "proxy-rewrite": { "uri": "/mock/mcp/echo" },
    "agent-gateway": {
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-ehr",
      "mock_policy": {
        "version": 3,
        "timeouts": { "query_record": 3 },
        "tools": {
          "query_record": { "level": "L1", "required_scopes": ["ehr:{owner}:read"], "owner_param": "recordId" },
          "update_record": { "level": "L2", "required_scopes": ["ehr:{owner}:write"], "owner_param": "recordId" }
        }
      },
      "mock_credentials": [
        { "channel": "header", "name": "X-MCP-Token", "value": "mcp-tok-e2e-7c1d" }
      ]
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "127.0.0.1", "port": 9080, "weight": 1 } ],
    "timeout": { "connect": 3, "send": 3, "read": 3 }
  }
}'

echo
# ── S6 独立超时：慢上游（sleep 10s）+ 工具级超时 1s ──
curl -s -X PUT "$ADMIN/routes/3" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/mcp/slow",
  "plugins": {
    "proxy-rewrite": { "uri": "/mock/mcp/slow" },
    "agent-gateway": {
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-slow",
      "mock_policy": {
        "version": 3,
        "timeouts": { "slow_tool": 1 },
        "tools": {
          "slow_tool": { "level": "L1", "required_scopes": ["ehr:{owner}:read"], "owner_param": "recordId" }
        }
      },
      "mock_credentials": [
        { "channel": "header", "name": "X-MCP-Token", "value": "mcp-tok-e2e-7c1d" }
      ]
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "127.0.0.1", "port": 9080, "weight": 1 } ],
    "timeout": { "connect": 1, "send": 1, "read": 1 }
  }
}'

echo
# ── SSE 网关路由（11.2）：建流治理 + read-timeout 兜底 idle 断连 ──
curl -s -X PUT "$ADMIN/routes/5" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/sse/chat",
  "plugins": {
    "agent-gateway": {
      "mode": "sse",
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-sse-chat",
      "sse_per_user": 1,
      "sse_heartbeat_interval": 15,
      "sse_idle_timeout": 30,
      "sse_total_timeout": 300
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "host.docker.internal", "port": 9001, "weight": 1 } ],
    "timeout": { "connect": 2, "send": 2, "read": 2 }
  }
}'

echo
# ── SSE idle 场景（11.2/S6）：1 chunk 后上游停发 → 网关 2s 断连 ──
curl -s -X PUT "$ADMIN/routes/7" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/sse/idle",
  "plugins": {
    "proxy-rewrite": { "uri": "/idle" },
    "agent-gateway": {
      "mode": "sse",
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-sse-idle",
      "sse_per_user": 5
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "host.docker.internal", "port": 9001, "weight": 1 } ],
    "timeout": { "connect": 2, "send": 2, "read": 2 }
  }
}'

echo
# ── SSE 取消 API（11.2/S4）：DELETE /agent/v1/sse/cancel/{streamId} ──
curl -s -X PUT "$ADMIN/routes/6" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/sse/cancel/*",
  "plugins": {
    "agent-gateway": {
      "mode": "sse_cancel",
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-sse-cancel"
    }
  }
}'

echo
# ── 11.3 etcd 动态策略路由：policy/credentials 走 etcd（TTL 3s 便于故障场景）──
curl -s -X PUT "$ADMIN/routes/8" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/mcp/dynamic",
  "plugins": {
    "proxy-rewrite": { "uri": "/mock/mcp/echo" },
    "agent-gateway": {
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-dynamic",
      "policy_from_etcd": true,
      "credentials_from_etcd": true,
      "policy_ttl": 8
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "127.0.0.1", "port": 9080, "weight": 1 } ],
    "timeout": { "connect": 3, "send": 3, "read": 3 }
  }
}'

echo
# ── 11.4 真实控制面路由：L2 裁决/凭证热路径/审计上报接 Java 控制面 ──
# （id=11：避开既有 1/2/3/4/8/9/10，9 为 slow mock）
# 控制面地址可经 CP_URL 覆盖（默认宿主 18081，8081 被 rmqbroker 占用）
CP_URL="${CP_URL:-http://host.docker.internal:18081}"
curl -s -X PUT "$ADMIN/routes/11" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/mcp/ctrl",
  "plugins": {
    "proxy-rewrite": { "uri": "/mock/mcp/echo" },
    "agent-gateway": {
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-ctrl",
      "control_plane_url": "'"$CP_URL"'",
      "internal_token": "e2e-internal-token",
      "cred_id": "cred-e2e-1001",
      "mock_policy": {
        "version": 1,
        "timeouts": {},
        "tools": {
          "query_record": { "level": "L1", "required_scopes": ["ehr:{owner}:read"], "owner_param": "recordId" },
          "update_record": { "level": "L2", "required_scopes": ["ehr:{owner}:write"], "owner_param": "recordId" }
        }
      }
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "127.0.0.1", "port": 9080, "weight": 1 } ],
    "timeout": { "connect": 3, "send": 3, "read": 3 }
  }
}'

echo
# ── mock 500 上游：恒 5xx（供 S6 熔断场景）──
curl -s -X PUT "$ADMIN/routes/10" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/mock/mcp/err",
  "plugins": {
    "serverless-pre-function": {
      "phase": "access",
      "functions": [
        "return function(conf, ctx) ngx.status = 500 ngx.say(\"mock_upstream_500\") ngx.exit(500) end"
      ]
    }
  }
}'

echo
# ── S6 熔断：5 次样本错误率 ≥50% 触发 OPEN，此后快速失败 503 ──
curl -s -X PUT "$ADMIN/routes/4" -H "X-API-KEY: $KEY" -H 'Content-Type: application/json' -d '{
  "uri": "/agent/v1/mcp/err",
  "plugins": {
    "proxy-rewrite": { "uri": "/mock/mcp/err" },
    "agent-gateway": {
      "jwt_secret": "e2e-integration-secret",
      "mcp_id": "mcp-err",
      "mock_policy": {
        "version": 3,
        "timeouts": {},
        "tools": {
          "failing_tool": { "level": "L1", "required_scopes": ["ehr:{owner}:read"], "owner_param": "recordId" }
        }
      },
      "mock_credentials": [
        { "channel": "header", "name": "X-MCP-Token", "value": "mcp-tok-e2e-7c1d" }
      ]
    }
  },
  "upstream": {
    "type": "roundrobin",
    "nodes": [ { "host": "127.0.0.1", "port": 9080, "weight": 1 } ],
    "timeout": { "connect": 3, "send": 3, "read": 3 }
  }
}'
echo
