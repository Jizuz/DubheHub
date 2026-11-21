"""SSE mock 上游（组 11.2 e2e）：

- GET /chat    每 0.5s 发一个业务 chunk（data: chat-<i>），共 4 个后 idle 60s
- GET /idle    发 1 个 chunk 后 idle 60s（供网关 read-timeout 断连场景）
- GET /forever 无限 chunk 每 0.3s（供取消/并发场景长连接）

响应头 Content-Type: text/event-stream + X-Accel-Buffering: no。
"""
import time

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):  # noqa: N802
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        # 关闭代理缓冲，保证 chunk 立即透传
        self.send_header("X-Accel-Buffering", "no")
        self.end_headers()
        try:
            if self.path.startswith("/idle"):
                self._send_chunk("idle-only")
                time.sleep(60)
            elif self.path.startswith("/forever"):
                i = 0
                while True:
                    self._send_chunk("tick-%d" % i)
                    i += 1
                    time.sleep(0.3)
            else:
                for i in range(4):
                    self._send_chunk("chat-%d" % i)
                    time.sleep(0.5)
                time.sleep(60)
        except (BrokenPipeError, ConnectionResetError):
            # 客户端断开（取消/超时断连）：等价于上游收到取消
            pass

    def _send_chunk(self, payload):
        self.wfile.write(("data: %s\n\n" % payload).encode())
        self.wfile.flush()

    def log_message(self, *args):  # 静默访问日志
        pass


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 9001), Handler).serve_forever()
