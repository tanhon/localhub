package com.localhub.outbox.config;

import com.localhub.outbox.job.OutboxTaskMonitor;
import com.localhub.outbox.job.OutboxEventProcessingJob;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.*;
import com.localhub.waitlist.config.*;
import com.localhub.waitlist.job.*;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.FixedDelayTask;

import java.time.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证任务开关、默认单线程风险和项目调度池配置，不启动数据库或业务任务 */
class OutboxSchedulingTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(OutboxSchedulingConfiguration.class,
                    WaitlistSchedulingConfiguration.class, WaitlistAllocationSchedulingConfiguration.class,
                    JobScan.class)
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(TaskScheduler.class, OutboxSchedulingTest::idleScheduler)
            .withBean(OutboxTaskMonitor.class, () -> mock(OutboxTaskMonitor.class),
                definition -> ((org.springframework.beans.factory.support.AbstractBeanDefinition) definition).setSynthetic(true))
            .withBean(OutboxEventMapper.class, () -> mock(OutboxEventMapper.class))
            .withBean(OutboxEventProcessingService.class, () -> mock(OutboxEventProcessingService.class))
            .withBean(OutboxEventFailureService.class, () -> mock(OutboxEventFailureService.class))
            .withBean(WaitlistEntryMapper.class, () -> mock(WaitlistEntryMapper.class))
            .withBean(WaitlistMaintenanceService.class, () -> mock(WaitlistMaintenanceService.class))
            .withBean(WaitlistAllocationService.class, () -> mock(WaitlistAllocationService.class));

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,false,true", "false,true,false", "false,true,true",
            "true,false,false", "true,false,true", "true,true,false", "true,true,true"})
    void threeSwitches_shouldIndependentlyControlJobsAndTaskRegistration(
            boolean outbox,
            boolean maintenance,
            boolean allocation
    ) {
        runner.withPropertyValues("localhub.outbox.processing.enabled=" + outbox,
                "localhub.waitlist.maintenance.enabled=" + maintenance,
                "localhub.waitlist.allocation.enabled=" + allocation).run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(outbox ? 1 : 0, context.getBeansOfType(OutboxEventProcessingJob.class).size());
            assertEquals(maintenance ? 1 : 0, context.getBeansOfType(WaitlistMaintenanceJob.class).size());
            assertEquals(allocation ? 1 : 0, context.getBeansOfType(WaitlistAllocationJob.class).size());
            int expected = (outbox ? 1 : 0) + (maintenance ? 1 : 0) + (allocation ? 1 : 0);
            int actual = context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class).values().stream()
                    .mapToInt(processor -> processor.getScheduledTasks().size()).sum();
            assertEquals(expected, actual);
            verifyNoInteractions(context.getBean(OutboxEventMapper.class),
                    context.getBean(OutboxEventProcessingService.class), context.getBean(OutboxEventFailureService.class));
        });
    }

    @Test
    void defaultOutboxAndCustomInterval_shouldUseFixedDelayAndInitialDelay() {
        var onlyOutbox = runner.withPropertyValues("localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false");
        onlyOutbox.run(context -> {
            assertNull(context.getStartupFailure());
            var tasks = context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks();
            assertEquals(1, tasks.size());
            var task = assertInstanceOf(FixedDelayTask.class, tasks.iterator().next().getTask());
            assertEquals(Duration.ofSeconds(5), task.getIntervalDuration());
            assertEquals(Duration.ofSeconds(5), task.getInitialDelayDuration());
        });
        onlyOutbox.withPropertyValues("localhub.outbox.processing.interval-ms=12345").run(context -> {
            assertNull(context.getStartupFailure());
            var task = assertInstanceOf(FixedDelayTask.class, context.getBean(ScheduledAnnotationBeanPostProcessor.class)
                    .getScheduledTasks().iterator().next().getTask());
            assertEquals(Duration.ofMillis(12345), task.getIntervalDuration());
            assertEquals(Duration.ofMillis(12345), task.getInitialDelayDuration());
        });
    }

    @Test
    void bootDefaultScheduler_shouldHaveOneWorkerAndBlockedTaskShouldDelayOtherTask() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(SchedulerProbe.class)
                .withPropertyValues("spring.threads.virtual.enabled=false")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var scheduler = context.getBean(ThreadPoolTaskScheduler.class);
                    assertEquals(1, scheduler.getScheduledThreadPoolExecutor().getCorePoolSize());
                    CountDownLatch occupied = new CountDownLatch(1);
                    CountDownLatch release = new CountDownLatch(1);
                    CountDownLatch second = new CountDownLatch(1);
                    scheduler.execute(() -> {
                        occupied.countDown();
                        try {
                            if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("释放信号超时");
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    try {
                        assertTrue(occupied.await(5, TimeUnit.SECONDS));
                        int before = scheduler.getScheduledThreadPoolExecutor().getQueue().size();
                        scheduler.execute(second::countDown);
                        assertEquals(1, second.getCount());
                        assertEquals(before + 1, scheduler.getScheduledThreadPoolExecutor().getQueue().size());
                    } finally {
                        release.countDown();
                    }
                    assertTrue(second.await(5, TimeUnit.SECONDS));
                });
    }

    @Test
    void applicationScheduler_shouldUseFourWorkersAndConfiguredThreadName() {
        applicationSchedulerRunner().run(context -> {
            assertNull(context.getStartupFailure());
            var scheduler = context.getBean(ThreadPoolTaskScheduler.class);
            assertEquals(4, scheduler.getScheduledThreadPoolExecutor().getCorePoolSize());

            String threadName = scheduler.submit(() -> Thread.currentThread().getName())
                    .get(5, TimeUnit.SECONDS);
            assertTrue(threadName.startsWith("localhub-scheduling-"));
        });
    }

    @Test
    void applicationScheduler_shouldRunAnotherTaskWhileOneWorkerIsBlocked() {
        applicationSchedulerRunner().run(context -> {
            assertNull(context.getStartupFailure());
            var scheduler = context.getBean(ThreadPoolTaskScheduler.class);
            CountDownLatch occupied = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);

            // 用信号控制等待，模拟慢任务，不依赖sleep猜测线程执行顺序
            var blockedTask = scheduler.submit(() -> {
                occupied.countDown();
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("释放信号超时");
                }
                return null;
            });

            try {
                assertTrue(occupied.await(5, TimeUnit.SECONDS));
                var otherTask = scheduler.submit(() -> "另一任务已完成");
                assertEquals("另一任务已完成", otherTask.get(5, TimeUnit.SECONDS));

                // 第二个任务已完成时，第一个任务仍未收到释放信号
                assertFalse(blockedTask.isDone());
                assertEquals(1L, release.getCount());
            } finally {
                // 即使断言失败也释放线程，避免测试自身留下阻塞任务
                release.countDown();
                blockedTask.get(5, TimeUnit.SECONDS);
            }
        });
    }

    /**
     * 加载仓库真实的基础YAML，只注册无业务行为的调度探针
     * 使用独立profile且隔离外部覆盖，不加载local配置及其私有文件
     */
    private static ApplicationContextRunner applicationSchedulerRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(SchedulerProbe.class)
                .withPropertyValues("spring.config.location=classpath:/application.yml",
                        "spring.profiles.active=scheduling-test", "spring.threads.virtual.enabled=false")
                .withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withInitializer(new ConfigDataApplicationContextInitializer());
    }

    private static TaskScheduler idleScheduler() {
        var scheduler = mock(TaskScheduler.class);
        when(scheduler.getClock()).thenReturn(Clock.systemUTC());
        doReturn(mock(ScheduledFuture.class)).when(scheduler).scheduleWithFixedDelay(
                any(Runnable.class), any(Instant.class), any(Duration.class));
        return scheduler;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = {OutboxEventProcessingJob.class, WaitlistAllocationJob.class})
    static class JobScan { }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulerProbe {
        @Bean ProbeJob probeJob() { return new ProbeJob(); }
    }

    static class ProbeJob {
        @Scheduled(initialDelay = 86_400_000, fixedDelay = 86_400_000)
        public void run() { }
    }
}
