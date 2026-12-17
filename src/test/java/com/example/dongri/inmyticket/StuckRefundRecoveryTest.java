package com.example.dongri.inmyticket;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.Payment;
import com.example.dongri.inmyticket.domain.PaymentStatus;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.Reservation;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.domain.Schedule;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.domain.SeatStatus;
import com.example.dongri.inmyticket.external.DemoPgClient;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.repository.SeatRepository;
import com.example.dongri.inmyticket.service.PaymentApprovalService;
import com.example.dongri.inmyticket.service.PaymentService;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

// 환불 응답을 못 받았을 때 돈과 예약이 어긋나지 않는지: 요청 전에 CANCELLING과 금액을 저장하고, 결과를 모르면 PG에 물어서 마무리.
// 공연 4일 전에 취소해 수수료 10%(환불 135,000원)인 예약을 씀. 복구는 테스트가 직접 호출하므로 스케줄러 주기를 늘림
@SpringBootTest(properties = "reservation.expiration-check-interval-ms=3600000")
public class StuckRefundRecoveryTest {

    private static final int PAID = 150_000;
    private static final int REFUND = 135_000;

    @Autowired private PaymentService paymentService;
    @Autowired private ReservationService reservationService;
    @Autowired private PaymentApprovalService paymentApprovalService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private SeatRepository seatRepository;
    @Autowired private ReservationRepository reservationRepository;
    @MockitoSpyBean private DemoPgClient demoPgClient;

    private Member member;
    private Seat seat;
    private Long reservationId;
    private String paymentKey;

    @BeforeEach
    void setUp() {
        member = TestFixtures.createAndSaveMember(memberRepository, "stuckRefund");
        seat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository, LocalDateTime.now().plusDays(4));
        reservationId = reservationService.reserve(member.getId(), seat.getId());
        edit("reservedAt", LocalDateTime.now().minusDays(2));   // 예매 후 24시간 무료 취소 구간은 지남
        paymentKey = "refund-key-" + UUID.randomUUID();
        paymentApprovalService.approve(member.getId(), reservationId, paymentKey, PgProvider.DEMO);
    }

    private void edit(String field, Object value) {
        Reservation reservation = reservation();
        ReflectionTestUtils.setField(reservation, field, value);
        reservationRepository.save(reservation);
    }

    private Reservation reservation() {
        return reservationRepository.findById(reservationId).orElseThrow();
    }

    private Payment payment() {
        return reservation().getPayment();
    }

    private void cancel() {
        paymentService.processCancel(member.getId(), reservationId);
    }

    private void refundFailsWith(ErrorCode code) {
        Mockito.doThrow(new BusinessException(code))
                .when(demoPgClient).cancel(Mockito.eq(paymentKey), Mockito.anyString(), Mockito.any());
    }

    // 환불 응답을 못 받고 10분이 지난 예약
    private void leaveStuck() {
        refundFailsWith(ErrorCode.PG_UNAVAILABLE);
        Assertions.assertThrows(BusinessException.class, this::cancel);
        edit("cancellingStartedAt", LocalDateTime.now().minusMinutes(10));
        Mockito.clearInvocations(demoPgClient);
        Mockito.doNothing().when(demoPgClient).cancel(Mockito.eq(paymentKey), Mockito.anyString(), Mockito.any());
    }

    private int recover() {
        return paymentService.recoverStuckRefunds(LocalDateTime.now().minusMinutes(5));
    }

    private void assertCancelledWithRefund(int refunded) {
        Assertions.assertEquals(ReservationStatus.CANCELLED, reservation().getStatus());
        Assertions.assertEquals(PaymentStatus.CANCELED, payment().getStatus());
        Assertions.assertEquals(refunded, payment().getRefundedAmount());
        Assertions.assertEquals(PAID - refunded, payment().getCancelFee());
        Assertions.assertEquals(SeatStatus.AVAILABLE, seatRepository.findById(seat.getId()).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("PG에 환불을 요청하는 시점에 이미 CANCELLING과 환불 금액이 저장돼 있다 (서버가 죽어도 기록이 남음)")
    void cancellingIsSavedBeforePgCall() {
        Mockito.doAnswer(call -> {
            Assertions.assertEquals(ReservationStatus.CANCELLING, reservation().getStatus());
            Assertions.assertEquals(REFUND, reservation().getCancellingRefundAmount());
            return null;
        }).when(demoPgClient).cancel(Mockito.eq(paymentKey), Mockito.anyString(), Mockito.eq(REFUND));

        cancel();

        assertCancelledWithRefund(REFUND);
        Assertions.assertNull(reservation().getCancellingStartedAt());
    }

    @Test
    @DisplayName("환불 응답을 못 받으면 CANCELLING으로 두고, 좌석을 풀지 않으며, 다시 취소해도 환불을 또 보내지 않는다")
    void refundTimeout_staysCancelling() {
        refundFailsWith(ErrorCode.PG_UNAVAILABLE);

        BusinessException first = Assertions.assertThrows(BusinessException.class, this::cancel);
        BusinessException second = Assertions.assertThrows(BusinessException.class, this::cancel);

        Assertions.assertEquals(ErrorCode.REFUND_RESULT_UNKNOWN, first.getErrorCode());
        Assertions.assertEquals(ErrorCode.CANCEL_ALREADY_PROCESSING, second.getErrorCode());
        Assertions.assertEquals(ReservationStatus.CANCELLING, reservation().getStatus());
        Assertions.assertEquals(SeatStatus.RESERVED, seatRepository.findById(seat.getId()).orElseThrow().getStatus());
        Mockito.verify(demoPgClient, Mockito.times(1)).cancel(Mockito.eq(paymentKey), Mockito.anyString(), Mockito.any());
    }

    @Test
    @DisplayName("PG가 환불을 거절하면 돈이 나가지 않았으므로 결제 완료로 되돌린다")
    void refundRejected_revertsToConfirmed() {
        refundFailsWith(ErrorCode.PAYMENT_REJECTED);

        BusinessException thrown = Assertions.assertThrows(BusinessException.class, this::cancel);

        Assertions.assertEquals(ErrorCode.PAYMENT_REJECTED, thrown.getErrorCode());
        Assertions.assertEquals(ReservationStatus.CONFIRMED, reservation().getStatus());
        Assertions.assertNull(reservation().getCancellingRefundAmount());
        Assertions.assertEquals(PaymentStatus.COMPLETED, payment().getStatus());
    }

    @Test
    @DisplayName("PG에서 환불된 것이 확인되면 다시 환불하지 않고 취소를 마무리한다")
    void stuck_refundedAtPg_cancelsWithoutSecondRefund() {
        leaveStuck();
        Mockito.doReturn(Optional.of(REFUND)).when(demoPgClient).findRefundedAmount(paymentKey);

        Assertions.assertEquals(1, recover());

        assertCancelledWithRefund(REFUND);
        Mockito.verify(demoPgClient, Mockito.never()).cancel(Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("환불 요청이 PG에 닿지 않았으면, 수수료가 30%로 바뀐 뒤라도 처음 정한 금액으로 다시 요청한다")
    void stuck_notRefunded_retriesWithOriginalAmount() {
        leaveStuck();
        moveShowTo(LocalDateTime.now().plusHours(30));
        Mockito.doReturn(Optional.empty()).when(demoPgClient).findRefundedAmount(paymentKey);

        Assertions.assertEquals(1, recover());

        Mockito.verify(demoPgClient).cancel(Mockito.eq(paymentKey), Mockito.anyString(), Mockito.eq(REFUND));
        assertCancelledWithRefund(REFUND);
    }

    @Test
    @DisplayName("PG의 실제 환불액이 요청한 금액과 다르면 PG 기준으로 기록한다")
    void stuck_differentAmount_followsPg() {
        leaveStuck();
        Mockito.doReturn(Optional.of(PAID)).when(demoPgClient).findRefundedAmount(paymentKey);

        recover();

        assertCancelledWithRefund(PAID);
    }

    @Test
    @DisplayName("환불된 뒤 공연이 시작됐어도 취소를 끝까지 반영한다")
    void stuck_showStarted_stillCancels() {
        leaveStuck();
        moveShowTo(LocalDateTime.now().minusMinutes(1));
        Mockito.doReturn(Optional.of(REFUND)).when(demoPgClient).findRefundedAmount(paymentKey);

        Assertions.assertEquals(1, recover());

        assertCancelledWithRefund(REFUND);
    }

    @Test
    @DisplayName("PG 조회가 실패하면 CANCELLING으로 두었다가 다음 주기에 마무리한다")
    void stuck_lookupFails_retriesNextTime() {
        leaveStuck();
        Mockito.doThrow(new BusinessException(ErrorCode.PG_UNAVAILABLE)).when(demoPgClient).findRefundedAmount(paymentKey);

        Assertions.assertEquals(0, recover());
        Assertions.assertEquals(ReservationStatus.CANCELLING, reservation().getStatus());

        Mockito.doReturn(Optional.of(REFUND)).when(demoPgClient).findRefundedAmount(paymentKey);
        Assertions.assertEquals(1, recover());
        assertCancelledWithRefund(REFUND);
    }

    @Test
    @DisplayName("방금 요청한 환불은 PG에 묻지 않는다")
    void inFlight_isNotLookedUp() {
        refundFailsWith(ErrorCode.PG_UNAVAILABLE);
        Assertions.assertThrows(BusinessException.class, this::cancel);

        Assertions.assertEquals(0, recover());

        Mockito.verify(demoPgClient, Mockito.never()).findRefundedAmount(paymentKey);
    }

    private void moveShowTo(LocalDateTime startTime) {
        Schedule schedule = scheduleRepository.findById(seat.getSchedule().getId()).orElseThrow();
        schedule.setStartTime(startTime);
        scheduleRepository.save(schedule);
    }
}
