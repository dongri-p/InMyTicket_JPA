package com.example.dongri.inmyticket.service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import com.example.dongri.inmyticket.api.dto.QueueStatusDto;
import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.Schedule;

import lombok.extern.slf4j.Slf4j;

// 예매 오픈 직후 몰리는 요청을 순번대로 흘려보내는 대기열 (Redis)
// - 회차의 예매 오픈 시각부터 window-minutes 동안 운영. 그 뒤에도 줄에 남은 사람이 있으면 다 빠질 때까지 계속 운영
//   (시간만 보고 닫으면 남은 대기자 전원이 입장 허가 없이 한꺼번에 예매로 들어옴 - 입장 속도 x 운영 시간보다 많이 몰릴 때)
// - 줄이 빈 것을 한 번 확인한 회차는 이 서버에서 다시 Redis를 보지 않음. 오픈 시각 없는 회차도 Redis를 쓰지 않음
// - 줄 서기: queue:{회차}:waiting (Sorted Set, 점수 = 줄 선 시각). 다시 요청해도 순번 유지(ZADD NX)
// - 입장: 1초마다 앞에서 admit-per-second명을 꺼내(ZPOPMIN) queue:{회차}:admitted:{회원} 키를 TTL로 줌
// - 예매 API는 좌석 락을 잡기 전에 이 키가 있는지만 봄
@Slf4j
@Service
public class BookingQueueService {

    // KEYS[1] = 줄, ARGV = 꺼낼 인원, 입장 TTL(초), 입장 키 앞부분. 꺼낸 인원 수를 돌려줌
    private static final RedisScript<Long> ADMIT_SCRIPT = RedisScript.of("""
            local popped = redis.call('ZPOPMIN', KEYS[1], ARGV[1])
            for i = 1, #popped, 2 do
                redis.call('SET', ARGV[3] .. popped[i], '1', 'EX', ARGV[2])
            end
            return #popped / 2
            """, Long.class);

    // KEYS[1] = 줄, KEYS[2] = 내 입장 키, ARGV = 회원, 줄 선 시각. 입장 확인과 줄 서기 사이에 입장 처리가 끼면 입장한 사람이 다시 줄에 서게 됨
    private static final RedisScript<Long> JOIN_SCRIPT = RedisScript.of("""
            if redis.call('EXISTS', KEYS[2]) == 0 then
                redis.call('ZADD', KEYS[1], 'NX', ARGV[2], ARGV[1])
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Duration window;
    private final Duration admissionTtl;
    private final int admitPerSecond;

    // 이 서버가 입장을 돌려야 할 회차들. 줄 서기·순번 조회가 들어올 때 넣고, 줄이 비면 뺌.
    // 한가할 때 스케줄러가 Redis를 전혀 부르지 않게 하려고 둠 (서버가 재시작돼도 대기 화면이 순번을 다시 물어오면 채워짐)
    private final Set<Long> activeScheduleIds = ConcurrentHashMap.newKeySet();

    // 운영 시간이 지난 뒤 줄이 빈 것을 확인한 회차. 한 번 비면 다시 줄을 세우지 않으므로 이후엔 Redis를 부르지 않음
    private final Set<Long> drainedScheduleIds = ConcurrentHashMap.newKeySet();

    public BookingQueueService(StringRedisTemplate redis,
                               @Value("${booking-queue.window-minutes}") long windowMinutes,
                               @Value("${booking-queue.admission-ttl-minutes}") long admissionTtlMinutes,
                               @Value("${booking-queue.admit-per-second}") int admitPerSecond) {
        this.redis = redis;
        this.window = Duration.ofMinutes(windowMinutes);
        this.admissionTtl = Duration.ofMinutes(admissionTtlMinutes);
        this.admitPerSecond = admitPerSecond;
    }

    // 대기열 운영 중인 회차인지: 예매 오픈 시각 ~ 오픈 + window, 그 뒤엔 줄이 다 빠질 때까지
    public boolean isQueueActive(Schedule schedule, LocalDateTime now) {
        return isQueueActive(QueueOpening.of(schedule), now);
    }

    public boolean isQueueActive(QueueOpening schedule, LocalDateTime now) {
        LocalDateTime openAt = schedule.bookingOpenAt();
        if (openAt == null || now.isBefore(openAt)) {
            return false;
        }
        if (now.isBefore(openAt.plus(window))) {
            return true;
        }
        return !isDrained(schedule.scheduleId());
    }

    // 운영 시간이 지난 회차의 줄이 비었는지. Redis가 응답하지 않으면 남은 사람이 있는지 알 수 없으므로
    // 운영 시간 안과 같이 503 (대기열을 건너뛰고 예매를 열어 주지 않음)
    private boolean isDrained(Long scheduleId) {
        if (drainedScheduleIds.contains(scheduleId)) {
            return true;
        }
        Long waiting = withRedis(() -> redis.opsForZSet().zCard(waitingKey(scheduleId)));
        if (waiting == null || waiting == 0) {
            drainedScheduleIds.add(scheduleId);
            return true;
        }
        return false;
    }

    // 줄 서기. 이미 서 있거나 입장한 회원이면 지금 상태를 그대로 돌려줌
    public QueueStatusDto join(Schedule schedule, Long memberId, LocalDateTime now) {
        return join(QueueOpening.of(schedule), memberId, now);
    }

    public QueueStatusDto join(QueueOpening schedule, Long memberId, LocalDateTime now) {
        if (!isQueueActive(schedule, now)) {
            return status(schedule, memberId, now);
        }
        Long scheduleId = schedule.scheduleId();
        return withRedis(() -> {
            redis.execute(JOIN_SCRIPT, List.of(waitingKey(scheduleId), admittedKey(scheduleId, memberId)),
                    memberId.toString(), String.valueOf(System.currentTimeMillis()));
            activeScheduleIds.add(scheduleId);
            return queueStatus(scheduleId, memberId);
        });
    }

    // 내 순번 (대기 화면이 주기적으로 물어봄)
    public QueueStatusDto status(Schedule schedule, Long memberId, LocalDateTime now) {
        return status(QueueOpening.of(schedule), memberId, now);
    }

    public QueueStatusDto status(QueueOpening schedule, Long memberId, LocalDateTime now) {
        if (schedule.isBeforeOpen(now)) {
            return QueueStatusDto.notOpen(schedule.bookingOpenAt());
        }
        if (!isQueueActive(schedule, now)) {
            return QueueStatusDto.noQueue();
        }
        Long scheduleId = schedule.scheduleId();
        return withRedis(() -> {
            activeScheduleIds.add(scheduleId);
            return queueStatus(scheduleId, memberId);
        });
    }

    // 예매 직전 확인: 대기열 운영 중인데 입장 허가가 없으면 좌석 락을 잡기 전에 거절
    public void assertAdmitted(Schedule schedule, Long memberId, LocalDateTime now) {
        if (!isQueueActive(schedule, now)) {
            return;
        }
        boolean admitted = withRedis(() -> Boolean.TRUE.equals(redis.hasKey(admittedKey(schedule.getId(), memberId))));
        if (!admitted) {
            throw new BusinessException(ErrorCode.QUEUE_ENTRY_REQUIRED);
        }
    }

    // 스케줄러가 1초마다 호출: 운영 중인 회차마다 앞에서 admit-per-second명 입장
    public void admitAll() {
        for (Long scheduleId : activeScheduleIds) {
            try {
                admitNext(scheduleId, admitPerSecond);
            } catch (DataAccessException e) {
                log.warn("대기열 입장 처리 실패. scheduleId={}, 원인={}", scheduleId, e.getMessage());
            }
        }
    }

    // 앞에서 count명을 꺼내 입장 허가. ZPOPMIN이라 서버가 여러 대여도 같은 사람을 두 번 꺼내지 않음
    // 꺼내기와 입장 키 쓰기를 한 스크립트로 묶음 - 따로 보내면 그 사이 순번을 물어본 사람은 줄에도 입장에도 없어 NOT_IN_QUEUE를 받음
    int admitNext(Long scheduleId, int count) {
        Long admitted = redis.execute(ADMIT_SCRIPT, List.of(waitingKey(scheduleId)),
                String.valueOf(count), String.valueOf(admissionTtl.toSeconds()), "queue:" + scheduleId + ":admitted:");
        if (admitted == null || admitted == 0) {
            activeScheduleIds.remove(scheduleId);
            return 0;
        }
        return admitted.intValue();
    }

    // 줄 -> 입장 키 순서로 봄. 입장 처리는 줄에서 빼기와 입장 키 쓰기를 한 번에 하므로,
    // 줄에서 못 찾았다면 그 전에 입장 처리가 끝나 입장 키가 이미 있음 (반대 순서면 두 조회 사이에 입장 처리가 끼어 둘 다 못 찾음)
    private QueueStatusDto queueStatus(Long scheduleId, Long memberId) {
        Long rank = redis.opsForZSet().rank(waitingKey(scheduleId), memberId.toString());
        if (rank != null) {
            long position = rank + 1;
            long estimatedWaitSeconds = (position + admitPerSecond - 1) / admitPerSecond;
            return QueueStatusDto.waiting(position, estimatedWaitSeconds, nextPollSeconds(estimatedWaitSeconds));
        }
        Long ttlSeconds = redis.getExpire(admittedKey(scheduleId, memberId));
        if (ttlSeconds != null && ttlSeconds > 0) {
            return QueueStatusDto.admitted(ttlSeconds);
        }
        // 줄에 없고 입장 허가도 없음 (아직 안 섰거나, 입장 시간이 지남) - 화면이 다시 줄을 세움
        return QueueStatusDto.notInQueue();
    }

    // 대기 화면이 다음에 순번을 물어볼 때까지의 간격. 모두 2초마다 물으면 대기자 수 / 2만큼 초당 요청이 옴(1만 명이면 5,000건)
    // 입장은 앞에서부터라 예상 대기가 긴 사람은 몇 초 늦게 물어봐도 순번 숫자가 조금 덜 자주 바뀔 뿐 입장이 늦어지지 않음.
    // 예상 대기가 줄어들면 간격도 짧아져 입장 직전(10초 이내)에는 2초마다 물어봄 -> 입장을 알게 되는 지연은 그대로 2초 안
    // (예상 대기는 이 서버의 입장 속도 기준. 서버가 여러 대면 입장이 더 빨라 예상보다 일찍 입장할 수 있음 - 그래도 입장 TTL 안)
    static long nextPollSeconds(long estimatedWaitSeconds) {
        if (estimatedWaitSeconds <= 10) {
            return 2;
        }
        if (estimatedWaitSeconds <= 60) {
            return 5;
        }
        return 10;
    }

    // 대기열 운영 중 Redis가 응답하지 않으면 503 (대기열을 건너뛰고 예매를 열어 주지는 않음)
    private <T> T withRedis(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {
            log.warn("대기열 저장소(Redis) 오류. 원인={}", e.getMessage());
            throw new BusinessException(ErrorCode.QUEUE_UNAVAILABLE, ErrorCode.QUEUE_UNAVAILABLE.getMessage(), e);
        }
    }

    private static String waitingKey(Long scheduleId) {
        return "queue:" + scheduleId + ":waiting";
    }

    private static String admittedKey(Long scheduleId, Long memberId) {
        return "queue:" + scheduleId + ":admitted:" + memberId;
    }
}
