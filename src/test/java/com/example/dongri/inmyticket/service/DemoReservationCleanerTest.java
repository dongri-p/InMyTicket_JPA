package com.example.dongri.inmyticket.service;

import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.domain.SeatStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.repository.SeatRepository;
import com.example.dongri.inmyticket.support.TestFixtures;

// 체험 계정의 오래된 결제 완료 예매만 자동 취소되는지 (다른 회원·최근 예매·시작한 공연은 그대로)
@SpringBootTest
public class DemoReservationCleanerTest {

    private static final long KEEP_MINUTES = 30;

    @Autowired private PaymentService paymentService;
    @Autowired private ReservationService reservationService;
    @Autowired private PaymentApprovalService paymentApprovalService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private SeatRepository seatRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private TransactionTemplate transactionTemplate;

    private Member demo;
    private Seat seat;
    private DemoReservationCleaner cleaner;

    @BeforeEach
    void setUp() {
        demo = TestFixtures.createAndSaveMember(memberRepository, "demoCleanup");
        seat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository);
        cleaner = new DemoReservationCleaner(memberRepository, reservationRepository, paymentService,
                demo.getLoginId(), KEEP_MINUTES);
    }

    private Long paidReservation(Member member, Seat target, long minutesAgo) {
        Long reservationId = reservationService.reserve(member.getId(), target.getId());
        paymentApprovalService.approve(member.getId(), reservationId, "demo-cleanup-" + UUID.randomUUID(), PgProvider.DEMO);
        update("update reservation set reserved_at = ? where reservation_id = ?",
                LocalDateTime.now().minusMinutes(minutesAgo), reservationId);
        return reservationId;
    }

    // 커넥션이 autocommit=false라 트랜잭션으로 감싸야 반영됨
    private void update(String sql, Object... args) {
        transactionTemplate.executeWithoutResult(status ->
                Assertions.assertEquals(1, jdbcTemplate.update(sql, args)));
    }

    private ReservationStatus statusOf(Long reservationId) {
        return reservationRepository.findById(reservationId).orElseThrow().getStatus();
    }

    @Test
    @DisplayName("보관 시간이 지난 체험 계정 예매는 취소되고 좌석이 돌아온다")
    void oldDemoReservation_isCancelled() {
        Long reservationId = paidReservation(demo, seat, KEEP_MINUTES + 1);

        cleaner.cancelOldReservations();

        Assertions.assertEquals(ReservationStatus.CANCELLED, statusOf(reservationId));
        Assertions.assertEquals(SeatStatus.AVAILABLE, seatRepository.findById(seat.getId()).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("방금 예매한 체험 계정 예매는 남는다")
    void recentDemoReservation_isKept() {
        Long reservationId = paidReservation(demo, seat, KEEP_MINUTES - 5);

        cleaner.cancelOldReservations();

        Assertions.assertEquals(ReservationStatus.CONFIRMED, statusOf(reservationId));
    }

    @Test
    @DisplayName("다른 회원의 예매는 오래돼도 건드리지 않는다")
    void otherMembersReservation_isKept() {
        Member other = TestFixtures.createAndSaveMember(memberRepository, "demoCleanupOther");
        Long reservationId = paidReservation(other, seat, KEEP_MINUTES + 1);

        cleaner.cancelOldReservations();

        Assertions.assertEquals(ReservationStatus.CONFIRMED, statusOf(reservationId));
    }

    @Test
    @DisplayName("이미 시작한 공연의 예매는 건너뛰고 나머지는 취소한다")
    void startedShow_isSkipped() {
        Long started = paidReservation(demo, seat, KEEP_MINUTES + 1);
        update("update schedule set start_time = ? where schedule_id = ?",
                LocalDateTime.now().minusHours(1), seat.getSchedule().getId());
        Long upcoming = paidReservation(demo, TestFixtures.createAndSaveAvailableSeat(scheduleRepository), KEEP_MINUTES + 1);

        cleaner.cancelOldReservations();

        Assertions.assertEquals(ReservationStatus.CONFIRMED, statusOf(started));
        Assertions.assertEquals(ReservationStatus.CANCELLED, statusOf(upcoming));
    }
}
