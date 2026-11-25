package com.example.dongri.inmyticket.service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.repository.ScheduleRepository;

import lombok.RequiredArgsConstructor;

// 대기 화면 폴링(대기자 수 x 2초에 한 번) 경로에서 DB를 거의 타지 않게 하는 캐시
// - 트랜잭션을 걸지 않음: readOnly 트랜잭션은 시작할 때 커넥션을 잡으므로, 캐시가 맞아도 요청마다 커넥션을 하나씩 빌리게 됨
// - 값이 만료되면 한 요청만 DB에 가고, 그동안 다른 요청은 이전 값을 받음 (처음이라 이전 값이 없으면 그 결과를 기다림).
//   만료 순간 수천 명이 동시에 DB로 가서 커넥션 풀(10개) 앞에 줄 서던 것을 막음 (perf/results/k6-poll-before-10000.txt)
@Component
@RequiredArgsConstructor
public class QueuePollCache {

    // 예매 오픈 시각은 회차를 만들 때만 정해짐. 10초는 지워진 회차를 잠깐 더 보여주는 정도
    private static final long OPENING_TTL_MILLIS = 10_000;
    // 잔여석은 대기 화면 안내용 (예매 가능 여부는 좌석 락에서 따로 확인)
    private static final long SEATS_TTL_MILLIS = 1_000;

    private final ScheduleRepository scheduleRepository;
    private final ScheduleService scheduleService;

    private final Map<Long, Cached<QueueOpening>> openings = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<QueueOpening>> openingLoads = new ConcurrentHashMap<>();
    private final Map<Long, Cached<Integer>> availableSeats = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<Integer>> seatLoads = new ConcurrentHashMap<>();

    private record Cached<T>(T value, long loadedAtMillis) {
    }

    // 없는 회차면 404 (없다는 결과는 캐시하지 않음)
    public QueueOpening opening(Long scheduleId) {
        return recent(openings, openingLoads, scheduleId, OPENING_TTL_MILLIS,
                () -> scheduleRepository.findById(scheduleId)
                        .map(QueueOpening::of)
                        .orElseThrow(() -> new BusinessException(ErrorCode.SCHEDULE_NOT_FOUND)));
    }

    public int availableSeats(Long scheduleId) {
        return recent(availableSeats, seatLoads, scheduleId, SEATS_TTL_MILLIS,
                () -> scheduleService.countAvailableSeats(List.of(scheduleId)).get(scheduleId));
    }

    private <T> T recent(Map<Long, Cached<T>> cache, Map<Long, CompletableFuture<T>> loads,
                         Long id, long ttlMillis, Supplier<T> loader) {
        Cached<T> cached = cache.get(id);
        if (cached != null && System.currentTimeMillis() - cached.loadedAtMillis() < ttlMillis) {
            return cached.value();
        }
        CompletableFuture<T> mine = new CompletableFuture<>();
        CompletableFuture<T> inFlight = loads.putIfAbsent(id, mine);
        if (inFlight != null) {
            // 다른 요청이 읽는 중
            return cached != null ? cached.value() : await(inFlight);
        }
        try {
            T value = loader.get();
            cache.put(id, new Cached<>(value, System.currentTimeMillis()));
            mine.complete(value);
            return value;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            loads.remove(id, mine);
        }
    }

    // 가상 스레드에서 기다려도 OS 스레드를 붙잡지 않음 (synchronized나 computeIfAbsent 안에서 DB를 읽으면 붙잡음)
    private static <T> T await(CompletableFuture<T> load) {
        try {
            return load.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }
}
