#!/bin/sh
# =============================================================================
# RocketMQ 一次性主题预建（rocketmq-topics-init job 容器内执行）
# 前置：broker.conf 已设 autoCreateTopicEnable=false → 所有业务 topic 必须
#       显式创建，漏建即生产/消费启动失败（fail-fast 而非静默建题）。
# 覆盖（4 个）：
#   hola_rag_doc_change  HolaRAG 文档变更事务消息
#   hola_rag_chunk_index HolaRAG 切片索引普通消息
#   veritas-metric-delta veritas 指标增量消费
#   veritas-metric-dlt   veritas 重试耗尽死信（DLQ）
# 注意：broker 向 namesrv 完成注册由 compose healthcheck（clusterList 探针）
#       保障；本脚本仍带独立重试兜底元数据同步窗口。
# =============================================================================
set -e

NAMESRV="${ROCKETMQ_NAMESRV:-rocketmq-namesrv:9876}"
CLUSTER="${ROCKETMQ_CLUSTER:-DefaultCluster}"
TOPICS="hola_rag_doc_change hola_rag_chunk_index veritas-metric-delta veritas-metric-dlt"

i=0
until sh mqadmin clusterList -n "$NAMESRV" >/dev/null 2>&1; do
  i=$((i + 1))
  if [ "$i" -ge 30 ]; then
    echo "[topics-init][FATAL] namesrv($NAMESRV) 60s 内未就绪，放弃"
    exit 1
  fi
  echo "[topics-init] 等待 broker 注册到 namesrv ... ($i/30)"
  sleep 2
done

for t in $TOPICS; do
  echo "[topics-init] 创建 topic: $t (cluster=$CLUSTER)"
  sh mqadmin updateTopic -n "$NAMESRV" -c "$CLUSTER" -t "$t" \
    || { echo "[topics-init][FATAL] topic $t 创建失败"; exit 1; }
done

echo "[topics-init] 当前 topic 清单："
sh mqadmin topicList -n "$NAMESRV" || true
echo "[topics-init] done"
