package com.example.dongri.inmyticket;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.Schedule;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.domain.SeatStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.service.PaymentService;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

// 한 사람이 예매 요청을 나눠 보내 결제 없이 좌석을 쓸어 담지 못하는지 (회원·회차별 최대 4석)
@SpringBootTest
public class MemberSeatLimitTest {

    @Autowired private ReservationService reservationService;
    @Autowired private PaymentService paymentService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ScheduleRepository scheduleRepository;

    private Member member;
    private List<Long> seatIds;

    @BeforeEach
    void setUp() {
        member = TestFixtures.createAndSaveMember(memberRepository, "seatLimit");
        seatIds = createSeats(10);
    }

    private List<Long> createSeats(int count) {
        Schedule schedule = new Schedule();
        schedule.setStartTime(LocalDateTime.now().plusDays(1));
        schedule.setTotalSeatCount(count);
        for (int i = 0; i < count; i++) {
            Seat seat = new Seat();
            seat.setStatus(SeatStatus.AVAILABLE);
            seat.setPrice(150_000);
            schedule.addSeat(seat);
        }
        return scheduleRepository.save(schedule).getSeats().stream().map(Seat::getId).toList();
    }

    private void assertLimitExceeded(List<Long> seats) {
        BusinessException thrown = Assertions.assertThrows(BusinessException.class,
                () -> reservationService.reserve(member.getId(), seats));
        Assertions.assertEquals("SEAT_LIMIT_EXCEEDED", thrown.getErrorCode().name());
    }

    @Test
    @DisplayName("요청을 나눠도 한 회차에 4석까지만 예매할 수 있다")
    void splitRequests_areLimited() {
        reservationService.reserve(member.getId(), seatIds.subList(0, 3));

        assertLimitExceeded(seatIds.subList(3, 5));
        reservationService.reserve(member.getId(), seatIds.subList(3, 4));
        assertLimitExceeded(seatIds.subList(4, 5));
    }

    @Test
    @DisplayName("취소한 좌석은 세지 않고, 다른 회차는 따로 센다")
    void cancelledAndOtherScheduleAreNotCounted() {
        Long reservationId = reservationService.reserve(member.getId(), seatIds.subList(0, 4));

        reservationService.reserve(member.getId(), createSeats(4));
        paymentService.processCancel(member.getId(), reservationId);
        reservationService.reserve(member.getId(), seatIds.subList(4, 8));
    }

    @Test
    @DisplayName("한 사람이 서로 다른 좌석 10개를 동시에 요청해도 정확히 4석만 잡힌다")
    void concurrentRequests_areLimited() throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger success = new AtomicInteger();
        Queue<String> failures = new ConcurrentLinkedQueue<>();
        for (Long seatId : seatIds) {
            executor.submit(() -> {
                try {
                    start.await();
                    reservationService.reserve(member.getId(), seatId);
                    success.incrementAndGet();
                } catch (BusinessException e) {
                    failures.add(e.getErrorCode().name());
                } catch (Exception e) {
                    failures.add(e.toString());
                }
            });
        }
        start.countDown();
        executor.shutdown();
        Assertions.assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));

        Assertions.assertEquals(4, success.get());
        Assertions.assertTrue(failures.stream().allMatch("SEAT_LIMIT_EXCEEDED"::equals), "예상 밖의 실패: " + failures);
    }
}
