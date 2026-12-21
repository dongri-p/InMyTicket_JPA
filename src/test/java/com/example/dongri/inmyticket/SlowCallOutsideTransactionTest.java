package com.example.dongri.inmyticket;

import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ScheduleRepository;
import com.example.dongri.inmyticket.service.BookingQueueService;
import com.example.dongri.inmyticket.service.MemberService;
import com.example.dongri.inmyticket.service.ReservationService;
import com.example.dongri.inmyticket.support.TestFixtures;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.persistence.EntityManagerFactory;

import java.util.concurrent.atomic.AtomicReference;

// 느릴 수 있는 외부 호출(대기열 Redis 확인, BCrypt 비교) 동안 DB 트랜잭션도, 커넥션을 쥔 EntityManager도 없어야 함
@SpringBootTest
public class SlowCallOutsideTransactionTest {

    @MockitoSpyBean private BookingQueueService bookingQueueService;
    @MockitoSpyBean private PasswordEncoder passwordEncoder;
    @Autowired private ReservationService reservationService;
    @Autowired private MemberService memberService;
    @Autowired private MemberRepository memberRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private EntityManagerFactory entityManagerFactory;

    @Test
    @DisplayName("예매할 때 대기열 입장 확인은 DB 트랜잭션 밖에서 한다")
    void queueCheck_runsOutsideTransaction() {
        AtomicReference<Boolean> inTransaction = new AtomicReference<>();
        Mockito.doAnswer(invocation -> {
            // 트랜잭션도 없고, 커넥션을 쥔 EntityManager도 스레드에 묶여 있지 않아야 함
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.hasResource(entityManagerFactory));
            return invocation.callRealMethod();
        }).when(bookingQueueService).assertAdmitted(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Member member = TestFixtures.createAndSaveMember(memberRepository, "queueOutsideTx");
        Seat seat = TestFixtures.createAndSaveAvailableSeat(scheduleRepository);

        reservationService.reserve(member.getId(), seat.getId());

        Assertions.assertEquals(Boolean.FALSE, inTransaction.get());
    }

    @Test
    @DisplayName("로그인할 때 BCrypt 비교는 DB 트랜잭션 밖에서 한다")
    void passwordCheck_runsOutsideTransaction() {
        AtomicReference<Boolean> inTransaction = new AtomicReference<>();
        Mockito.doAnswer(invocation -> {
            // 트랜잭션도 없고, 커넥션을 쥔 EntityManager도 스레드에 묶여 있지 않아야 함
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.hasResource(entityManagerFactory));
            return invocation.callRealMethod();
        }).when(passwordEncoder).matches(ArgumentMatchers.any(), ArgumentMatchers.any());

        Assertions.assertThrows(RuntimeException.class, () -> memberService.login("no-such-user-outside-tx", "wrong-password", "10.9.9.9"));

        Assertions.assertEquals(Boolean.FALSE, inTransaction.get());
    }
}
