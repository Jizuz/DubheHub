package com.dubhehub.agentgateway.authz;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicLong;

/** 策略配置版本（进程内单调递增；多副本部署时由 etcd txn 比对兜底防旧覆新）。 */
@Service
public class PolicyVersionService {

    private static final Logger log =
            LoggerFactory.getLogger(PolicyVersionService.class);

    private final AtomicLong version = new AtomicLong(System.currentTimeMillis());

    private final ApplicationEventPublisher publisher;

    public PolicyVersionService(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    public long currentVersion() {
        return version.get();
    }

    /** 策略变更后递增版本并发布事件（推送失效的触发源）。 */
    public long bumpAndPublish(String subjectId) {
        long next = bump();
        log.info("policy version bumped: version={}, subjectId={}",
                next, subjectId);
        publisher.publishEvent(new PolicyChangedEvent(next, subjectId));
        return next;
    }

    /** 仅递增版本（flow 等其它配置域复用同一单调序列，各自发事件）。 */
    public long bump() {
        return version.incrementAndGet();
    }
}
