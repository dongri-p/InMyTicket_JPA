package com.example.dongri.inmyticket.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.repository.ScheduleRepository;

class QueuePollCacheTest {

    private final ScheduleRepository scheduleRepository = mock(ScheduleRepository.class);
    private final ScheduleService scheduleService = mock(ScheduleService.class);
    private final QueuePollCache cache = new QueuePollCache(scheduleRepository, scheduleService);

    @Test
    @DisplayName("처음 묻는 순간 100명이 동시에 와도 잔여석은 한 번만 센다")
    void firstLoad_onlyOneQuery() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queries = new AtomicInteger();
        when(scheduleService.countAvailableSeats(any())).thenAnswer(inv -> {
            queries.incrementAndGet();
            release.await(5, TimeUnit.SECONDS);
            return Map.of(1L, 42);
        });

        List<Integer> results = callConcurrently(100, () -> cache.availableSeats(1L), release);

        Assertions.assertEquals(1, queries.get());
        results.forEach(r -> Assertions.assertEquals(42, r));
    }

    @Test
    @DisplayName("만료 뒤 다시 세는 동안 다른 요청은 기다리지 않고 이전 값을 받는다")
    void refresh_othersGetPreviousValue() throws Exception {
        when(scheduleService.countAvailableSeats(any())).thenReturn(Map.of(1L, 10));
        Assertions.assertEquals(10, cache.availableSeats(1L));
        Thread.sleep(1100);

        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queries = new AtomicInteger();
        when(scheduleService.countAvailableSeats(any())).thenAnswer(inv -> {
            queries.incrementAndGet();
            release.await(5, TimeUnit.SECONDS);
            return Map.of(1L, 9);
        });

        List<Integer> results = callConcurrently(100, () -> cache.availableSeats(1L), release);

        Assertions.assertEquals(1, queries.get());
        Assertions.assertEquals(99, results.stream().filter(r -> r == 10).count());
        Assertions.assertEquals(1, results.stream().filter(r -> r == 9).count());
        Assertions.assertEquals(9, cache.availableSeats(1L));
    }

    @Test
    @DisplayName("없는 회차는 404이고, 없다는 결과는 캐시하지 않는다")
    void missingSchedule_notCached() {
        when(scheduleRepository.findById(7L)).thenReturn(Optional.empty());

        Assertions.assertThrows(BusinessException.class, () -> cache.opening(7L));
        Assertions.assertThrows(BusinessException.class, () -> cache.opening(7L));
        verify(scheduleRepository, times(2)).findById(7L);
    }

    // n개 가상 스레드가 동시에 call을 부르고, 모두 출발한 뒤 release를 열어 DB 조회를 끝냄
    private static <T> List<T> callConcurrently(int n, java.util.concurrent.Callable<T> call, CountDownLatch release)
            throws Exception {
        CountDownLatch started = new CountDownLatch(n);
        List<Future<T>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    started.countDown();
                    return call.call();
                }));
            }
            started.await(5, TimeUnit.SECONDS);
            Thread.sleep(200);
            release.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(5, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}
