package com.chainline.engine;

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
        engine.failTimedOutWaits();
    }
}
