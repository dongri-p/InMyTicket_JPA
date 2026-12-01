package com.example.dongri.inmyticket;

import java.util.UUID;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.service.PaymentService;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

// 토스 서버에 연결 자체를 못 하면(연결 거부) 승인 요청은 PG에 가지 않은 게 확실하다.
// 이런 결제를 '결과 모름(PROCESSING)'으로 두면 복구 스케줄러가 돌 때까지 다시 결제할 수 없고,
// 그 사이 예약이 만료되면 좌석까지 잃음 (전용 연결 풀 측정에서 가짜 PG가 연결 17건을 거부했을 때 실제로 이렇게 남았음)
@SpringBootTest(properties = "toss.base-url=http://127.0.0.1:1")   // 아무도 듣지 않는 포트 -> 연결 거부
public class PgConnectFailureTest {

    @Autowired private PaymentService paymentService;
    @Autowired private ReservationService reservationService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private ReservationRepository reservationRepository;

    @Test
    @DisplayName("PG에 연결하지 못한 승인은 결과 모름이 아니라 청구 없는 실패로 끝나고 예약은 PENDING으로 남는다")
    void connectRefused_keepsReservationPending() {
        Member member = TestFixtures.createAndSaveMember(memberRepository, "connectRefused");
        Long reservationId = reservationService.reserve(member.getId(), TestFixtures.createAndSaveAvailableSeat(scheduleRepository).getId());
        int price = reservationRepository.findById(reservationId).orElseThrow().getTotalPrice();

        BusinessException thrown = Assertions.assertThrows(BusinessException.class,
                () -> paymentService.processPayment(member.getId(), reservationId, PgProvider.TOSS, "refused-" + UUID.randomUUID(),
                        PaymentService.orderIdPrefix(reservationId) + "refused", price));

        Assertions.assertEquals("PG_NOT_REACHED", thrown.getErrorCode().name());
        Assertions.assertEquals(ReservationStatus.PENDING, reservationRepository.findById(reservationId).orElseThrow().getStatus());
    }
}
