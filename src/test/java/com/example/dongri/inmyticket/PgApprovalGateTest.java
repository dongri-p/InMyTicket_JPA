package com.example.dongri.inmyticket;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.service.PaymentService;
import com.example.dongri.inmyticket.service.PgApprovalGate;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

// PG 승인 동시 요청 제한(여기선 1건, 대기 0.2초): 자리를 못 얻은 결제는 PG에 보내기 전에 PG_BUSY로 끝나고
// 예약은 PROCESSING(결과 모름)이 아니라 PENDING 그대로라 바로 다시 결제할 수 있다
@SpringBootTest(properties = {"payment.pg-max-concurrent-approvals=1", "payment.pg-approval-wait-ms=200"})
public class PgApprovalGateTest {

    @Autowired private PaymentService paymentService;
    @Autowired private ReservationService reservationService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private ReservationRepository reservationRepository;

    private Long pay(Member member, Long reservationId) {
        int price = reservationRepository.findById(reservationId).orElseThrow().getTotalPrice();
        return paymentService.processPayment(member.getId(), reservationId, PgProvider.DEMO, "gate-" + UUID.randomUUID(),
                PaymentService.orderIdPrefix(reservationId) + "gate", price);
    }

    @Test
    @DisplayName("PG 승인 자리가 없으면 PG_BUSY로 끝나고 예약은 PENDING으로 남아 다시 결제할 수 있다")
    void busy_keepsReservationPending() throws InterruptedException {
        Member first = TestFixtures.createAndSaveMember(memberRepository, "gateFirst");
        Member second = TestFixtures.createAndSaveMember(memberRepository, "gateSecond");
        Long firstReservation = reservationService.reserve(first.getId(), TestFixtures.createAndSaveAvailableSeat(scheduleRepository).getId());
        Long secondReservation = reservationService.reserve(second.getId(), TestFixtures.createAndSaveAvailableSeat(scheduleRepository).getId());

        // 첫 결제가 데모 PG 통신(1.5초) 중인 동안
        AtomicReference<Exception> firstFailure = new AtomicReference<>();
        Thread firstPayment = new Thread(() -> {
            try {
                pay(first, firstReservation);
            } catch (Exception e) {
                firstFailure.set(e);
            }
        });
        firstPayment.start();
        Thread.sleep(300);

        // 두 번째 결제는 0.2초 기다려도 자리가 없어 PG에 가지 않음
        BusinessException busy = Assertions.assertThrows(BusinessException.class, () -> pay(second, secondReservation));
        Assertions.assertEquals(ErrorCode.PG_BUSY, busy.getErrorCode());
        Assertions.assertEquals(ReservationStatus.PENDING, reservationRepository.findById(secondReservation).orElseThrow().getStatus());

        firstPayment.join();
        Assertions.assertNull(firstFailure.get());
        Assertions.assertEquals(ReservationStatus.CONFIRMED, reservationRepository.findById(firstReservation).orElseThrow().getStatus());

        // 자리가 나면 같은 예약을 다시 결제할 수 있음
        Assertions.assertNotNull(pay(second, secondReservation));
        Assertions.assertEquals(ReservationStatus.CONFIRMED, reservationRepository.findById(secondReservation).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("승인 동시 제한이 토스 연결 풀보다 작지 않으면 기동을 막는다")
    void limitNotBelowPool_failsAtStartup() {
        Assertions.assertThrows(IllegalStateException.class, () -> new PgApprovalGate(1000, 0, 1000));
        Assertions.assertThrows(IllegalStateException.class, () -> new PgApprovalGate(1200, 0, 1000));
        Assertions.assertDoesNotThrow(() -> new PgApprovalGate(950, 0, 1000));
    }
}
