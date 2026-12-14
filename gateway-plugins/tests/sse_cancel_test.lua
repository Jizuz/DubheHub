-- 10.3（红）sse-governance 双通道取消：
-- TCP 断连感知触发上游取消（sse-S3）、cancel API 幂等（sse-S4）、
-- 标准化终止事件收尾。
-- 路径基准：模块根（gateway-plugins/）。统一单基准后，拆仓时只需改一处。
package.path = package.path .. ";./src/?.lua"

local sg = require("src.sse_governance")

local cases = {}

local function make_registry()
    local state = { cancels = 0 }
    local r = sg.new_cancel_registry()
    return r, state, function()
        state.cancels = state.cancels + 1
        return true
    end
end

cases["spec-sse-S3 tcp close triggers upstream cancel once"] =
function()
    local r, state, cancel_fn = make_registry()
    r:register("req-001", cancel_fn)
    r:notify_downstream_closed("req-001")
    assert(state.cancels == 1, "TCP 断连必须触发上游取消: "
        .. state.cancels)
    -- 断连后迟到事件不重复取消
    r:notify_downstream_closed("req-001")
    assert(state.cancels == 1, "同一连接只取消上游一次: "
        .. state.cancels)
end

cases["spec-sse-S4 cancel api idempotent"] = function()
    local r, state, cancel_fn = make_registry()
    r:register("req-88101", cancel_fn)
    local r1 = r:cancel("req-88101")
    local r2 = r:cancel("req-88101")
    assert(r1.ok and r2.ok, "两次调用均返回成功（幂等）")
    assert(not r1.already and r2.already,
        "第二次应标记 already，不再转发上游")
    assert(state.cancels == 1, "上游只收到一次有效取消: "
        .. state.cancels)
end

cases["spec-sse-S4 cancel unknown request is safe no-op"] =
function()
    local r = sg.new_cancel_registry()
    local res = r:cancel("req-not-exist")
    assert(res.ok and res.already,
        "未知 request_id 幂等成功（已终止/不存在视为已取消）")
end

cases["spec-sse-S4 standardized terminate event after cancel"] =
function()
    local r, _, cancel_fn = make_registry()
    r:register("req-term", cancel_fn)
    local res = r:cancel("req-term")
    assert(res.terminate_event,
        "取消后必须返回标准化终止事件")
    local ev = res.terminate_event
    assert(ev.type == "stream.terminated"
        and ev.request_id == "req-term"
        and ev.reason == "client_cancelled",
        "终止事件含 type/request_id/reason")
    -- 双通道（断连）与超时终止事件同样标准化
    r:register("req-term2", cancel_fn)
    local res2 = r:notify_downstream_closed("req-term2")
    assert(res2.terminate_event.reason == "client_disconnected",
        "断连终止事件 reason=client_disconnected")
end

cases["spec-sse-S3 released stream frees cancel handle"] =
function()
    local r, state, cancel_fn = make_registry()
    r:register("req-rel", cancel_fn)
    r:release("req-rel") -- 流自然结束
    local res = r:cancel("req-rel")
    assert(res.ok and res.already, "已释放流再取消为幂等成功")
    assert(state.cancels == 0, "自然结束的流不再触发上游取消: "
        .. state.cancels)
    assert(r:size() == 0, "句柄释放后注册表为空")
end

return cases
