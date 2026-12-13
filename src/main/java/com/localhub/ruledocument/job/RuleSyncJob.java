package com.localhub.ruledocument.job;

import com.localhub.ruledocument.service.RuleSyncWorker;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "localhub.rule-sync.scheduling", name = "enabled", havingValue = "true")
public class RuleSyncJob {
    private final RuleSyncWorker worker;

    @Scheduled(fixedDelayString = "${localhub.rule-sync.scheduling.interval-ms:3000}")
    public void poll() {
        worker.runOnce();
    }
}
