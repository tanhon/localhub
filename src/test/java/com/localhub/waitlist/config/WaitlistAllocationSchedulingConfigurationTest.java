package com.localhub.waitlist.config;

import com.localhub.waitlist.job.WaitlistAllocationJob;
import com.localhub.waitlist.job.WaitlistMaintenanceJob;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistAllocationService;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.FixedDelayTask;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 使用真实包扫描和调度注册验证配置，模拟调度器避免测试期间真正触发任务
 */
class WaitlistAllocationSchedulingConfigurationTest {
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-20T08:00:00Z"), ZoneOffset.UTC);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ConfigurationScan.class)
            .withBean(Clock.class, () -> CLOCK)
            .withBean(TaskScheduler.class, WaitlistAllocationSchedulingConfigurationTest::idleScheduler)
            .withBean(WaitlistEntryMapper.class, () -> mock(WaitlistEntryMapper.class))
            .withBean(WaitlistAllocationService.class, () -> mock(WaitlistAllocationService.class))
            .withBean(WaitlistMaintenanceService.class, () -> mock(WaitlistMaintenanceService.class));

    @Test
    @DisplayName("默认通过普通组件扫描注册两个任务")
    void configuration_shouldDiscoverAndScheduleJobsByDefault() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(1, context.getBeansOfType(WaitlistAllocationJob.class).size());
            assertEquals(1, context.getBeansOfType(WaitlistMaintenanceJob.class).size());
            assertEquals(2, context.getBean(ScheduledAnnotationBeanPostProcessor.class)
                    .getScheduledTasks().size());
        });
    }

    @Test
    @DisplayName("单独启用转正任务时，默认首次延迟和固定延迟均为5秒")
    void configuration_shouldUseFiveSecondDefaultsForAllocation() {
        runner.withPropertyValues("localhub.waitlist.maintenance.enabled=false").run(context -> {
            assertNull(context.getStartupFailure());
            FixedDelayTask task = onlyAllocationTask(context);
            assertEquals(Duration.ofSeconds(5), task.getIntervalDuration());
            assertEquals(Duration.ofSeconds(5), task.getInitialDelayDuration());
        });
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, false", "true, true", "false, false"})
    @DisplayName("转正与清理开关独立，关闭后既不注册任务Bean也不注册其调度")
    void configuration_shouldRespectIndependentSwitches(boolean maintenance, boolean allocation) {
        runner.withPropertyValues(
                "localhub.waitlist.maintenance.enabled=" + maintenance,
                "localhub.waitlist.allocation.enabled=" + allocation
        ).run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(allocation ? 1 : 0, context.getBeansOfType(WaitlistAllocationJob.class).size());
            assertEquals(maintenance ? 1 : 0, context.getBeansOfType(WaitlistMaintenanceJob.class).size());
            int expectedTasks = (maintenance ? 1 : 0) + (allocation ? 1 : 0);
            if (expectedTasks == 0) {
                assertTrue(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class).isEmpty());
                verifyNoInteractions(context.getBean(TaskScheduler.class));
            } else {
                assertEquals(expectedTasks, context.getBean(ScheduledAnnotationBeanPostProcessor.class)
                        .getScheduledTasks().size());
            }
            // 确认测试只注册调度，没有真的执行后台业务
            verifyNoInteractions(context.getBean(WaitlistEntryMapper.class),
                    context.getBean(WaitlistAllocationService.class),
                    context.getBean(WaitlistMaintenanceService.class));
        });
    }

    @Test
    @DisplayName("转正间隔配置同时应用于首次延迟和固定延迟，且不依赖清理开关")
    void configuration_shouldApplyConfiguredIntervalWithoutMaintenance() {
        runner.withPropertyValues(
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.interval-ms=12345"
        ).run(context -> {
            assertNull(context.getStartupFailure());
            FixedDelayTask task = onlyAllocationTask(context);
            Duration expected = Duration.ofMillis(12345);
            assertEquals(expected, task.getIntervalDuration());
            assertEquals(expected, task.getInitialDelayDuration());
            verify(context.getBean(TaskScheduler.class)).scheduleWithFixedDelay(
                    any(Runnable.class), any(Instant.class), eq(expected));
        });
    }

    /**
     * 单独启用转正时核对实际注册的唯一任务，不依赖Spring内部Runnable包装类型
     */
    private FixedDelayTask onlyAllocationTask(ApplicationContext context) {
        assertEquals(1, context.getBeansOfType(WaitlistAllocationJob.class).size());
        assertTrue(context.getBeansOfType(WaitlistMaintenanceJob.class).isEmpty());
        var scheduledTasks = context.getBean(ScheduledAnnotationBeanPostProcessor.class)
                .getScheduledTasks();
        assertEquals(1, scheduledTasks.size());
        return assertInstanceOf(FixedDelayTask.class, scheduledTasks.iterator().next().getTask());
    }

    /**
     * 记录调度请求但不创建线程，不依赖sleep等待任务触发
     */
    private static TaskScheduler idleScheduler() {
        TaskScheduler scheduler = mock(TaskScheduler.class);
        when(scheduler.getClock()).thenReturn(CLOCK);
        doReturn(mock(ScheduledFuture.class)).when(scheduler).scheduleWithFixedDelay(
                any(Runnable.class), any(Instant.class), any(Duration.class));
        return scheduler;
    }

    /**
     * 模拟应用对配置包的正常扫描，防止显式导入掩盖缺少@Configuration的问题
     */
    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = WaitlistAllocationSchedulingConfiguration.class)
    static class ConfigurationScan {
    }
}
