package com.example.dongri.inmyticket.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

// 가상 스레드를 켜면 스프링 부트는 SimpleAsyncTaskScheduler를 쓰는데, 이 스케줄러는 fixedDelay 작업을 전부 스레드 하나에서 돌림.
// 그래서 결제 복구가 토스 응답을 기다리면(건당 최대 30초) 1초마다 도는 대기열 입장까지 함께 멈췄음.
// 작업마다 스레드를 하나씩 쓸 수 있게 풀을 두어 서로 막지 않게 함.
// fixedRate로 바꾸지 않은 이유: 앞 실행이 끝나기 전에 다음 실행이 겹쳐, 같은 예약을 두 번 조회하거나 한꺼번에 더 많이 입장시킬 수 있음
@Configuration
public class SchedulingConfig {

    // @Scheduled 작업 수 이상이어야 함 (SchedulerIsolationTest가 확인)
    private static final int POOL_SIZE = 10;

    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(POOL_SIZE);
        scheduler.setThreadNamePrefix("scheduling-");
        return scheduler;
    }
}
