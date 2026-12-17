package com.example.dongri.inmyticket;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.domain.SeatStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.SeatRepository;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

import org.junit.jupiter.api.Assertions; // 🌟 임포트 꼬일 일 없는 순수 JUnit 5
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

@SpringBootTest
public class ReservationServiceTest {

    @Autowired private ReservationService reservationService;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private SeatRepository seatRepository;
    @Autowired private MemberRepository memberRepository;

    @Test
    @DisplayName("동시에 100명이 딱 하나 남은 좌석을 예매하려고 광클해도, 정확히 1명만 성공해야 한다.")
    public void 동시에_100명_티켓팅_테스트() throws InterruptedException {
        // given
        // 같은 회원의 요청은 회원 락에서 한 줄로 서므로, 좌석 락 경쟁을 보려면 서로 다른 회원이어야 함
        List<Member> members = IntStream.range(0, 100)
                .mapToObj(i -> TestFixtures.createAndSaveMember(memberRepository, "ticketingUser"))
                .toList();

        // 이 테스트는 순수 좌석 락 경쟁만 검증하므로, 회차(Schedule)에 속하지 않은 좌석을 그대로 둠
        Seat seat = new Seat();
        seat.setStatus(SeatStatus.AVAILABLE);
        seatRepository.save(seat);

        long reservationCountBefore = reservationRepository.count();

        int threadCount = members.size();
        ExecutorService executorService = Executors.newFixedThreadPool(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch latch = new CountDownLatch(threadCount);

        AtomicInteger successCount = new AtomicInteger();
        Queue<Exception> failures = new ConcurrentLinkedQueue<>();

        // when
        for (Member member : members) {
            executorService.submit(() -> {
                try {
                    start.await();
                    reservationService.reserve(member.getId(), seat.getId());
                    successCount.incrementAndGet(); 
                } catch (Exception e) {
                    failures.add(e);
                } finally {
                    latch.countDown(); 
                }
            });
        }

        start.countDown();
        latch.await();
        executorService.shutdown();

        // then: AssertJ 대신 순수 JUnit 5로 철저하게 검증!
        System.out.println("=== 동시성 테스트 결과 ===");
        System.out.println("티켓팅 성공 인원: " + successCount.get());
        System.out.println("티켓팅 실패(튕김) 인원: " + failures.size());

        // 기대하는값(1), 실제결과값 순서로 넣는 정석 JUnit 5 문법
        Assertions.assertEquals(1, successCount.get());
        // 실패한 99건이 모두 '이미 예매된 좌석' 때문인지 확인
        Assertions.assertEquals(99, failures.size());
        List<Exception> unexpected = failures.stream()
                .filter(e -> !(e instanceof BusinessException be
                        && be.getErrorCode() == ErrorCode.SEAT_ALREADY_RESERVED))
                .toList();
        Assertions.assertTrue(unexpected.isEmpty(), "예상 밖의 실패: " + unexpected);
        // 다른 테스트가 같은 컨텍스트에서 먼저 만들어둔 예약 행이 섞여도 이 테스트가 만든 증가분(1건)만 검증
        Assertions.assertEquals(reservationCountBefore + 1, reservationRepository.count());
    }
}