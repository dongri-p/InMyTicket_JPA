package com.example.dongri.inmyticket;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

// 토스 조회처럼 오래 걸리는 스케줄 작업이 있어도, 1초마다 도는 대기열 입장 같은 다른 작업이 멈추지 않는지.
// 실제 작업과 같은 fixedDelay 작업 두 개(멈춘 작업, 짧은 작업)를 앱 컨텍스트에 더해 확인
@SpringBootTest
public class SchedulerIsolationTest {

    @TestConfiguration
    static class Jobs {
        @Bean
        SlowJob slowJob() {
            return new SlowJob();
        }

        @Bean
        QuickJob quickJob() {
            return new QuickJob();
        }
    }

    static class SlowJob {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Scheduled(fixedDelay = 100)
        void waitForPg() throws InterruptedException {
            started.countDown();
            release.await();
        }
    }

    static class QuickJob {
        final AtomicInteger runs = new AtomicInteger();

        @Scheduled(fixedDelay = 100)
        void admit() {
            runs.incrementAndGet();
        }
    }

    @Autowired private SlowJob slowJob;
    @Autowired private QuickJob quickJob;
    @Autowired private ScheduledAnnotationBeanPostProcessor scheduledJobs;
    @Autowired private ThreadPoolTaskScheduler taskScheduler;

    @AfterEach
    void releaseSlowJob() {
        slowJob.release.countDown();
    }

    @Test
    @DisplayName("스케줄 작업 하나가 응답을 기다리며 멈춰 있어도 다른 작업은 제때 돈다")
    void slowJobDoesNotBlockOthers() throws InterruptedException {
        Assertions.assertTrue(slowJob.started.await(10, TimeUnit.SECONDS), "느린 작업이 시작되지 않음");
        int before = quickJob.runs.get();

        Thread.sleep(2000);

        int during = quickJob.runs.get() - before;
        Assertions.assertTrue(during >= 5, "느린 작업이 멈춘 2초 동안 짧은 작업이 " + during + "번만 실행됨");
    }

    @Test
    @DisplayName("스케줄러 스레드는 스케줄 작업 수보다 적지 않다 (작업을 늘리고 풀을 안 늘리면 다시 서로 막힘)")
    void poolCoversEveryJob() {
        int jobs = scheduledJobs.getScheduledTasks().size();
        int threads = taskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize();

        Assertions.assertTrue(threads >= jobs, "작업 " + jobs + "개, 스레드 " + threads + "개");
    }
}
