package com.dubhehub.llmproxy.proxy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 请求体顶层 model 字段改写器（任务分级模型路由的别名闭环）。
 *
 * <p>调用方在请求体 {@code model} 字段声明<b>业务语义别名</b>（model_code，
 * 如 intent-lite / med-reasoning），而上游厂商只认自己的<b>真实模型标识</b>
 * （upstream_model，如 qwen3.8-flash）。本组件在每次转发尝试前把顶层
 * {@code model} 改写为<b>当前候选</b>的 upstream_model——跨厂商切换后
 * 第二家收到自己家的模型名（契约 v2 第三透传例外）。
 *
 * <p><b>硬约束</b>：
 * <ul>
 *   <li>只改写顶层 {@code model} 一个字段，其余字段语义不变
 *       （tools / messages / response_format 零接触——方案 D2）；</li>
 *   <li>{@code model} 与 upstream_model 同值时<b>原字节返回</b>
 *       （存量直写厂商模型名的调用零影响）；</li>
 *   <li>解析失败降级为原样返回 + ERROR 日志
 *       （治理改写不阻断业务调用，上游行为等同改写前）。</li>
 * </ul>
 */
@Component
public class ModelRewriter {

    private static final Logger log = LoggerFactory.getLogger(ModelRewriter.class);

    private final ObjectMapper mapper;

    public ModelRewriter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 把请求体顶层 model 改写为候选真实模型标识。
     *
     * @param body          原始请求体（调用方声明的别名）
     * @param upstreamModel 当前候选的 upstream_model
     * @return 改写后的请求体；同值或不可改写时原样返回
     */
    public String rewrite(String body, String upstreamModel) {
        if (body == null || upstreamModel == null || upstreamModel.isEmpty()) {
            return body;
        }
        try {
            JsonNode root = mapper.readTree(body);
            if (!root.isObject()) {
                return body;
            }
            JsonNode model = root.path("model");
            if (!model.isTextual() || upstreamModel.equals(model.asText())) {
                // 同值短路：字节零接触（存量直写厂商模型名的调用零影响）
                return body;
            }
            ((ObjectNode) root).put("model", upstreamModel);
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            // 降级：原样转发 + ERROR 告警（治理改写不阻断业务调用）
            log.error("model rewrite degraded, forwarding original body", e);
            return body;
        }
    }
}
