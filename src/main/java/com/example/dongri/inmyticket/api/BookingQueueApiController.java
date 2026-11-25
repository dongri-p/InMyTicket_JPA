package com.example.dongri.inmyticket.api;

import java.time.LocalDateTime;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.dongri.inmyticket.api.dto.QueueStatusDto;
import com.example.dongri.inmyticket.config.AuthenticatedMember;
import com.example.dongri.inmyticket.service.BookingQueueService;
import com.example.dongri.inmyticket.service.QueuePollCache;

import lombok.RequiredArgsConstructor;

// 회차 예매 대기열 - 로그인한 회원만 (순번은 회원 기준)
@RestController
@RequiredArgsConstructor
public class BookingQueueApiController {

    private final BookingQueueService bookingQueueService;
    // 회차 오픈 시각·잔여석은 캐시에서 (순번 조회는 대기자 수만큼 2초마다 들어오므로 매번 DB를 읽으면 커넥션 풀 앞에 줄이 섬)
    private final QueuePollCache queuePollCache;

    // 줄 서기 (이미 서 있으면 순번 유지)
    @PostMapping("/api/v1/schedules/{scheduleId}/queue")
    public QueueStatusDto join(
            @AuthenticationPrincipal AuthenticatedMember authenticatedMember,
            @PathVariable Long scheduleId) {

        return withAvailableSeats(bookingQueueService.join(queuePollCache.opening(scheduleId),
                authenticatedMember.getMemberId(), LocalDateTime.now()), scheduleId);
    }

    // 내 순번·입장 여부 (대기 화면이 몇 초마다 물어봄)
    @GetMapping("/api/v1/schedules/{scheduleId}/queue/me")
    public QueueStatusDto myStatus(
            @AuthenticationPrincipal AuthenticatedMember authenticatedMember,
            @PathVariable Long scheduleId) {

        return withAvailableSeats(bookingQueueService.status(queuePollCache.opening(scheduleId),
                authenticatedMember.getMemberId(), LocalDateTime.now()), scheduleId);
    }

    // 기다리는 사람에게만 남은 좌석을 알려줌 (매진이어도 줄은 유지 - 결제 안 된 예약이 풀리면 좌석이 다시 생김)
    private QueueStatusDto withAvailableSeats(QueueStatusDto status, Long scheduleId) {
        if (!status.isWaiting()) {
            return status;
        }
        return status.withAvailableSeats(queuePollCache.availableSeats(scheduleId));
    }
}
