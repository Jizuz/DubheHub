package com.dubhehub.llmproxy.fake;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 可编程的假 Watch（测试用）。
 *
 * <p>用于<b>确定性</b>地验证 {@code LlmPolicyWatcher} 的事件处理逻辑——
 * 真实 etcd 的 watch 事件投递在实测中存在偶发丢失（且 gRPC 通道偶发断流），
 * 用真实 etcd 验证 watcher 逻辑会把「环境抖动」误判为「代码缺陷」。
 *
 * <p>本假件让测试能精确控制：何时建立、何时收到 PUT/DELETE 事件。
 */
public class FakeWatch implements Watch {

    /** 捕获的监听器（测试据此推送事件）。 */
    private final List<Consumer<WatchResponse>> listeners = new ArrayList<>();
    /** 捕获的监听参数（测试可断言 prefix/revision/createNotify）。 */
    private ByteSequence prefix;
    private WatchOption option;

    @Override
    public Watcher watch(ByteSequence key, WatchOption watchOption,
                         Watch.Listener listener) {
        throw new UnsupportedOperationException("测试只用 Consumer 形态");
    }

    @Override
    public void requestProgress() {
        // 假件无需进度通知
    }

    @Override
    public Watcher watch(ByteSequence key, WatchOption watchOption,
                         Consumer<WatchResponse> consumer) {
        this.prefix = key;
        this.option = watchOption;
        listeners.add(consumer);
        return new NoopWatcher();
    }

    @Override
    public Watcher watch(ByteSequence key, Consumer<WatchResponse> consumer) {
        return watch(key, WatchOption.DEFAULT, consumer);
    }

    @Override
    public Watcher watch(ByteSequence key, Consumer<WatchResponse> consumer,
                         Consumer<Throwable> errorHandler) {
        return watch(key, WatchOption.DEFAULT, consumer);
    }

    @Override
    public Watcher watch(ByteSequence key, Consumer<WatchResponse> consumer,
                         Consumer<Throwable> errorHandler, Runnable onCompletion) {
        return watch(key, WatchOption.DEFAULT, consumer);
    }

    @Override
    public Watcher watch(ByteSequence key, WatchOption watchOption,
                         Consumer<WatchResponse> consumer, Consumer<Throwable> errorHandler) {
        return watch(key, watchOption, consumer);
    }

    @Override
    public Watcher watch(ByteSequence key, WatchOption watchOption,
                         Consumer<WatchResponse> consumer, Consumer<Throwable> errorHandler,
                         Runnable onCompletion) {
        return watch(key, watchOption, consumer);
    }

    @Override
    public void close() {
        listeners.clear();
    }

    /** 测试：向所有监听器推送一个响应。 */
    public void emit(WatchResponse response) {
        for (Consumer<WatchResponse> listener : listeners) {
            listener.accept(response);
        }
    }

    /** 测试：监听的键前缀。 */
    public ByteSequence prefix() {
        return prefix;
    }

    /** 测试：监听参数。 */
    public WatchOption option() {
        return option;
    }

    /** 空 Watcher（测试不需要真实 watcher 句柄）。 */
    private static final class NoopWatcher implements Watcher {
        @Override
        public void close() {
            // 无需处理
        }

        @Override
        public void requestProgress() {
            // 无需处理
        }
    }
}
