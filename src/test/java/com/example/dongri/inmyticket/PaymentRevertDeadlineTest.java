package com.example.dongri.inmyticket;

import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.Reservation;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.UUID;

// 결제를 시작했다가 승인되지 않아 PENDING으로 되돌린 예약은, 되돌린 시각부터 결제 시간을 다시 받아야 함
// (예약 시각 기준이면 예약 9분 뒤 결제를 시작해 복구 스케줄러가 되돌리는 순간 바로 만료돼 다시 결제할 수 없었음)
@SpringBootTest
public class PaymentRevertDeadlineTest {

    @Autowired private ReservationService reservationService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private ReservationRepository reservationRepository;

    @Test
    @DisplayName("결제가 되돌려진 예약은 예약 시각이 오래됐어도 되돌린 직후엔 자동 만료되지 않는다")
    void revertedPayment_getsNewPaymentWindow() {
        Long reservationId = reservedTwentyMinutesAgo("revertWindow");
        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        reservationService.beginPaymentProcessing(reservation.getMember().getId(), reservationId, reservation.getTotalPrice(),
                "revert-key-" + UUID.randomUUID(), PgProvider.DEMO);
        reservationService.revertProcessingToPending(reservationId);

        reservationService.expireStalePendingReservations(LocalDateTime.now().minusMinutes(10));

        Assertions.assertEquals(ReservationStatus.PENDING, reservationRepository.findById(reservationId).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("되돌린 뒤에도 결제 시간이 지나면 자동 만료된다")
    void revertedPayment_expiresAfterNewWindow() {
        Long reservationId = reservedTwentyMinutesAgo("revertExpire");
        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        reservationService.beginPaymentProcessing(reservation.getMember().getId(), reservationId, reservation.getTotalPrice(),
                "revert-key-" + UUID.randomUUID(), PgProvider.DEMO);
        reservationService.revertProcessingToPending(reservationId);
        Reservation reverted = reservationRepository.findById(reservationId).orElseThrow();
        ReflectionTestUtils.setField(reverted, "paymentRevertedAt", LocalDateTime.now().minusMinutes(15));
        reservationRepository.save(reverted);

        reservationService.expireStalePendingReservations(LocalDateTime.now().minusMinutes(10));

        Assertions.assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(reservationId).orElseThrow().getStatus());
    }

    private Long reservedTwentyMinutesAgo(String loginIdPrefix) {
        Member member = TestFixtures.createAndSaveMember(memberRepository, loginIdPrefix);
        Seat seat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository);
        Long reservationId = reservationService.reserve(member.getId(), seat.getId());
        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        ReflectionTestUtils.setField(reservation, "reservedAt", LocalDateTime.now().minusMinutes(20));
        reservationRepository.save(reservation);
        return reservationId;
    }
}
