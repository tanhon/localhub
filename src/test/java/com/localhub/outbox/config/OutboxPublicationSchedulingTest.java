package com.localhub.outbox.config;

import com.localhub.outbox.job.OutboxTaskMonitor;
import com.localhub.messaging.publisher.WaitlistAllocationPublisher;
import com.localhub.outbox.job.OutboxPublicationJob;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxPublicationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.config.FixedDelayTask;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证两个开关和间隔绑定，不启动实际扫描 */
class OutboxPublicationSchedulingTest {

    @Test
    void defaultPropertiesShouldKeepRabbitMqFlowDisabled() {
        new ApplicationContextRunner()
                .withPropertyValues("spring.config.location=classpath:/application.yml")
                .withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var environment = context.getEnvironment();
                    assertEquals(false, environment.getProperty("localhub.messaging.rabbitmq.enabled", Boolean.class));
                    assertEquals(false, environment.getProperty("localhub.waitlist.capacity-events.enabled", Boolean.class));
                    assertEquals(false, environment.getProperty("localhub.outbox.publication.enabled", Boolean.class));
                    assertEquals(500, environment.getProperty("localhub.outbox.publication.interval-ms", Integer.class));
                    assertEquals(1, environment.getProperty("localhub.outbox.publication.workers", Integer.class));
                    assertEquals(false, environment.getProperty(
                            "localhub.messaging.rabbitmq.allocation-consumer.enabled", Boolean.class));
                });
    }

    @ParameterizedTest
    @CsvSource({"true,true,true", "false,true,false", "true,false,false"})
    void shouldRegisterOnlyWhenBothSwitchesAreEnabled(
            boolean rabbitEnabled,
            boolean jobEnabled,
            boolean expected
    ) {
        new ApplicationContextRunner()
                .withUserConfiguration(OutboxPublicationSchedulingConfiguration.class)
                .withBean(OutboxTaskMonitor.class, () -> mock(OutboxTaskMonitor.class),
                    definition -> ((org.springframework.beans.factory.support.AbstractBeanDefinition) definition).setSynthetic(true))
                .withBean(OutboxEventMapper.class, () -> mock(OutboxEventMapper.class))
                .withBean(OutboxPublicationService.class, () -> mock(OutboxPublicationService.class))
                .withBean(WaitlistAllocationPublisher.class, () -> mock(WaitlistAllocationPublisher.class))
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(TaskScheduler.class, OutboxPublicationSchedulingTest::idleScheduler)
                .withPropertyValues(
                        "localhub.messaging.rabbitmq.enabled=" + rabbitEnabled,
                        "localhub.outbox.publication.enabled=" + jobEnabled,
                        "localhub.outbox.publication.interval-ms=7200",
                        "localhub.outbox.publication.workers=2"
                )
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(expected ? 1 : 0, context.getBeansOfType(OutboxPublicationJob.class).size());
                    assertEquals(expected, context.containsBean("outboxPublicationExecutor"));
                    if (expected) {
                        var workers = context.getBean("outboxPublicationExecutor", ThreadPoolTaskExecutor.class);
                        assertEquals(2, workers.getCorePoolSize());
                        assertEquals(2, workers.getMaxPoolSize());
                        assertEquals(2, workers.getQueueCapacity());
                        var scheduled = context.getBean(ScheduledAnnotationBeanPostProcessor.class)
                                .getScheduledTasks();
                        assertEquals(1, scheduled.size());
                        var task = assertInstanceOf(FixedDelayTask.class, scheduled.iterator().next().getTask());
                        assertEquals(Duration.ofMillis(7200), task.getInitialDelayDuration());
                        assertEquals(Duration.ofMillis(7200), task.getIntervalDuration());
                    }
                });
    }

    private static TaskScheduler idleScheduler() {
        var scheduler = mock(TaskScheduler.class);
        when(scheduler.getClock()).thenReturn(Clock.systemUTC());
        return scheduler;
    }
}
