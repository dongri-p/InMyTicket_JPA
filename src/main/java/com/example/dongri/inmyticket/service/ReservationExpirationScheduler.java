package com.example.dongri.inmyticket.service;

import java.time.LocalDateTime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 결제 없이 방치된 PENDING 예약의 좌석 회수 + PROCESSING·CANCELLING에 고착된 예약 복구를 주기적으로 수행
@Slf4j
@Component
@RequiredArgsConstructor
public class ReservationExpirationScheduler {

    private final ReservationService reservationService;
    private final PaymentService paymentService;

    @Value("${reservation.pending-timeout-minutes}")
    private long pendingTimeoutMinutes;

    @Value("${reservation.processing-timeout-minutes}")
    private long processingTimeoutMinutes;

    @Scheduled(fixedDelayString = "${reservation.expiration-check-interval-ms}")
    public void releaseExpiredPendingReservations() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(pendingTimeoutMinutes);
        int expiredCount = reservationService.expireStalePendingReservations(cutoff);
        if (expiredCount > 0) {
            log.info("결제 미완료로 {}건의 예약을 자동 취소했습니다. (기준 시각: {})", expiredCount, cutoff);
        }
    }

    // PG 응답을 못 받았거나 서버가 죽어 PROCESSING에 고착된 예약을, PG에 승인 여부를 물어 확정하거나 PENDING으로 복구
    @Scheduled(fixedDelayString = "${reservation.expiration-check-interval-ms}")
    public void recoverStuckProcessingReservations() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(processingTimeoutMinutes);
        int recoveredCount = paymentService.recoverStuckPayments(cutoff);
        if (recoveredCount > 0) {
            log.warn("결제 진행 중(PROCESSING) 상태로 고착된 {}건의 예약을 정리했습니다. (기준 시각: {})", recoveredCount, cutoff);
        }
    }

    // 환불 응답을 못 받았거나 서버가 죽어 CANCELLING에 남은 예약을, PG에 물어 취소를 마무리
    @Scheduled(fixedDelayString = "${reservation.expiration-check-interval-ms}")
    public void recoverStuckCancellingReservations() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(processingTimeoutMinutes);
        int recoveredCount = paymentService.recoverStuckRefunds(cutoff);
        if (recoveredCount > 0) {
            log.warn("환불 중(CANCELLING) 상태로 남은 {}건의 예약을 정리했습니다. (기준 시각: {})", recoveredCount, cutoff);
        }
    }
}
