package com.chainline.engine;

import com.chainline.audit.AuditContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class WaitTimeoutScheduler {
    private final ChainEngine engine;

    public WaitTimeoutScheduler(ChainEngine engine) {
        this.engine = engine;
    }

    @Scheduled(fixedDelay = 250)
    public void tick() {
        AuditContext.set("scheduler");
        try {
            engine.failTimedOutWaits();
        } finally {
            AuditContext.clear();
        }
    }
}
