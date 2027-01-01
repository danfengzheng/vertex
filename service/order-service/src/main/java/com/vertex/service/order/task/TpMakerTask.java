package com.vertex.service.order.task;

import com.vertex.service.order.service.impl.TpMakerReconciler;
import com.vertex.service.order.service.impl.TpMakerService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 止盈挂单对账线程。与止损线程分开，且刻意不注册为 Spring Bean 的调度器（同 StopLossTakeProfitTask）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "vertex.trading", name = "enabled", havingValue = "true")
public class TpMakerTask {

    private static final long INTERVAL_MS = 3000;

    private final TpMakerReconciler reconciler;
    private final TpMakerService tpMakerService;
    private final AtomicBoolean nudged = new AtomicBoolean();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tp-maker");
        t.setDaemon(true);
        return t;
    });

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        tpMakerService.onNudge(this::nudge);
        executor.scheduleWithFixedDelay(this::runOnce, INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void nudge() {
        if (!nudged.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                nudged.set(false);
                runOnce();
            });
        } catch (RejectedExecutionException e) {
            nudged.set(false);
        }
    }

    @PreDestroy
    public void stop() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                log.warn("[TpMaker] still running after 15s, giving up waiting");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void runOnce() {
        try {
            reconciler.runOnce();
        } catch (Throwable t) {
            log.error("[TpMaker] round failed, will retry: {}", t.getMessage(), t);
        }
    }
}
