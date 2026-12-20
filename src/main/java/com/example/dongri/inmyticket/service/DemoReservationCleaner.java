package com.example.dongri.inmyticket.service;

import java.time.LocalDateTime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;

import lombok.extern.slf4j.Slf4j;

// 방문자가 함께 쓰는 체험 계정의 오래된 결제 완료 예매를 취소해, 다음 방문자도 예매해 볼 수 있게 함
// (결제 전 예매는 ReservationExpirationScheduler가 모든 회원에 대해 이미 정리함)
@Slf4j
@Component
public class DemoReservationCleaner {

    private final MemberRepository memberRepository;
    private final ReservationRepository reservationRepository;
    private final PaymentService paymentService;
    private final String demoLoginId;
    private final long keepMinutes;

    public DemoReservationCleaner(MemberRepository memberRepository, ReservationRepository reservationRepository,
                                  PaymentService paymentService,
                                  @Value("${demo.login-id}") String demoLoginId,
                                  @Value("${demo.reservation-keep-minutes}") long keepMinutes) {
        this.memberRepository = memberRepository;
        this.reservationRepository = reservationRepository;
        this.paymentService = paymentService;
        this.demoLoginId = demoLoginId;
        this.keepMinutes = keepMinutes;
    }

    @Scheduled(fixedDelayString = "${reservation.expiration-check-interval-ms}")
    public void cancelOldReservations() {
        memberRepository.findByLoginId(demoLoginId).ifPresent(this::cancelOldReservationsOf);
    }

    // 사용자가 취소할 때와 같은 흐름(PG 환불 -> 좌석 복구)을 탐. 한 건이 실패해도 나머지는 계속하고 다음 주기에 다시 시도
    private void cancelOldReservationsOf(Member demo) {
        LocalDateTime now = LocalDateTime.now();
        int cancelled = 0;
        for (Long reservationId : reservationRepository.findConfirmedIdsToCleanUp(
                demoLoginId, now.minusMinutes(keepMinutes), now)) {
            try {
                paymentService.processCancel(demo.getId(), reservationId);
                cancelled++;
            } catch (RuntimeException e) {
                log.warn("체험 계정 예매(id={}) 자동 취소 실패. 원인={}", reservationId, e.toString());
            }
        }
        if (cancelled > 0) {
            log.info("체험 계정의 오래된 예매 {}건을 자동 취소했습니다.", cancelled);
        }
    }
}
