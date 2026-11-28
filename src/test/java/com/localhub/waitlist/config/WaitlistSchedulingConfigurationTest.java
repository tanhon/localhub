package com.localhub.waitlist.config;

import com.localhub.waitlist.job.WaitlistMaintenanceJob;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class WaitlistSchedulingConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(WaitlistSchedulingConfiguration.class)
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(WaitlistEntryMapper.class, () -> mock(WaitlistEntryMapper.class))
            .withBean(WaitlistMaintenanceService.class, () -> mock(WaitlistMaintenanceService.class));

    @Test
    void configuration_shouldRegisterSchedulerJobByDefault() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(1, context.getBeansOfType(WaitlistMaintenanceJob.class).size());
        });
    }

    @Test
    void configuration_shouldDisableAutomaticJobWhenRequested() {
        runner.withPropertyValues("localhub.waitlist.maintenance.enabled=false").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(WaitlistMaintenanceJob.class).isEmpty());
        });
    }
}
