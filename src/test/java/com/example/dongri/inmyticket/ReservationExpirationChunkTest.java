package com.example.dongri.inmyticket;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.Reservation;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.domain.SeatStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.repository.SeatRepository;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

// 자동 만료를 묶음(여기선 2건)으로 끊어 처리: 여러 묶음에 걸쳐도 다 만료되고, 문제 있는 예약 하나가 나머지를 막지 않는다
@SpringBootTest(properties = "reservation.expire-chunk-size=2")
public class ReservationExpirationChunkTest {

    @Autowired private ReservationService reservationService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private SeatRepository seatRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Autowired private PlatformTransactionManager transactionManager;

    private Member member;

    private void sql(String statement, Object... args) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> jdbcTemplate.update(statement, args));
    }

    @BeforeEach
    void setUp() {
        member = TestFixtures.createAndSaveMember(memberRepository, "expireChunk");
    }

    // 방치 시간이 지난 PENDING 예약
    private Long staleReservation(Seat seat) {
        Long reservationId = reservationService.reserve(member.getId(), seat.getId());
        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        ReflectionTestUtils.setField(reservation, "reservedAt", LocalDateTime.now().minusMinutes(20));
        reservationRepository.save(reservation);
        return reservationId;
    }

    @Test
    @DisplayName("만료 대상이 여러 묶음에 걸쳐도 모두 취소되고 좌석이 돌아온다")
    void expiresAcrossChunks() {
        List<Long> reservationIds = new ArrayList<>();
        List<Long> seatIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {   // 묶음 2건 -> 2 + 2 + 1
            Seat seat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository);
            seatIds.add(seat.getId());
            reservationIds.add(staleReservation(seat));
        }
        Seat freshSeat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository);
        Long fresh = reservationService.reserve(member.getId(), freshSeat.getId());

        int expired = reservationService.expireStalePendingReservations(LocalDateTime.now().minusMinutes(10));

        Assertions.assertTrue(expired >= 5);   // 같은 DB를 쓰는 다른 테스트의 방치 예약이 섞일 수 있음
        for (Long id : reservationIds) {
            Assertions.assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(id).orElseThrow().getStatus());
        }
        for (Long id : seatIds) {
            Assertions.assertEquals(SeatStatus.AVAILABLE, seatRepository.findById(id).orElseThrow().getStatus());
        }
        Assertions.assertEquals(ReservationStatus.PENDING, reservationRepository.findById(fresh).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("좌석 정보가 깨진 예약이 있어도 그 예약만 남고 같은 묶음·다른 묶음의 예약은 만료된다")
    void brokenReservation_doesNotBlockOthers() {
        Seat brokenSeat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository);
        Long broken = staleReservation(brokenSeat);
        // 같은 좌석을 가리키는 티켓을 하나 더 넣어 좌석 수 검증이 실패하게 만듦 (데이터가 깨진 예약)
        // 커넥션 풀이 auto-commit을 꺼 두어 트랜잭션 없이 넣으면 커넥션 반납 때 롤백되므로 트랜잭션으로 감쌈
        sql("insert into ticket (reservation_id, seat_id) values (?, ?)", broken, brokenSeat.getId());

        List<Long> others = new ArrayList<>();
        for (int i = 0; i < 3; i++) {   // broken과 같은 묶음 1건 + 다음 묶음 2건
            others.add(staleReservation(TestFixtures.createAndSaveAvailableSeat(scheduleRepository)));
        }

        reservationService.expireStalePendingReservations(LocalDateTime.now().minusMinutes(10));

        Assertions.assertEquals(ReservationStatus.PENDING, reservationRepository.findById(broken).orElseThrow().getStatus());
        Assertions.assertEquals(SeatStatus.RESERVED, seatRepository.findById(brokenSeat.getId()).orElseThrow().getStatus());
        for (Long id : others) {
            Assertions.assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(id).orElseThrow().getStatus());
        }

        // 다음 테스트에 깨진 예약이 남지 않게 정리
        sql("delete from ticket where reservation_id = ?", broken);
        sql("update reservation set status = 'CANCELLED' where reservation_id = ?", broken);
        sql("update seat set status = 'AVAILABLE' where seat_id = ?", brokenSeat.getId());
    }
}
