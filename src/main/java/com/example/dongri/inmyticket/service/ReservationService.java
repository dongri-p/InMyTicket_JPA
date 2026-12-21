package com.example.dongri.inmyticket.service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.CancelFeePolicy;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.api.dto.ReservationListDto;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.Payment;
import com.example.dongri.inmyticket.domain.RefundQuote;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.Reservation;
import com.example.dongri.inmyticket.domain.ReservationStatus;
import com.example.dongri.inmyticket.domain.Schedule;
import com.example.dongri.inmyticket.domain.Seat;
import com.example.dongri.inmyticket.domain.SeatStatus;
import com.example.dongri.inmyticket.repository.MemberRepository;
import com.example.dongri.inmyticket.repository.ReservationRepository;
import com.example.dongri.inmyticket.repository.SeatRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;


@Slf4j
@Service
@Transactional(readOnly = true)

@RequiredArgsConstructor
public class ReservationService {

    private final ReservationRepository reservationRepository;
    private final MemberRepository memberRepository;
    private final SeatRepository seatRepository;
    private final BookingQueueService bookingQueueService;
    private final PlatformTransactionManager transactionManager;

    // 자동 만료를 한 트랜잭션에서 처리할 예약 수. 한 번에 다 하면 IN 목록이 커져(약 15,000개 이상) MySQL이 범위 조회를 포기하고
    // 예약 테이블 전체를 훑으며 FOR UPDATE로 전부 잠금 -> 만료와 상관없는 예매(새 예약 INSERT)까지 끝날 때까지 막힘
    @Value("${reservation.expire-chunk-size:500}")
    private int expireChunkSize;

    // 한 회원이 한 회차에서 잡을 수 있는 좌석 수 (요청 한 번의 제한 CreateReservationRequest와 같은 값)
    private static final int MAX_SEATS_PER_SCHEDULE = 4;

    // 예매 오픈 전 안내 문구의 시각 형식 (예: 10월 30일 20:00)
    private static final DateTimeFormatter OPEN_AT_FORMAT = DateTimeFormatter.ofPattern("M월 d일 HH:mm");

    // 좌석 1개 예매 - 좌석 목록 버전에 위임
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Long reserve(Long memberId, Long seatId) {
        return reserve(memberId, List.of(seatId));
    }

    // 티켓 예매하기 (같은 회차 좌석 여러 개를 예약 1건으로 묶음)
    // 예매 오픈·대기열 입장 확인은 DB 트랜잭션 밖에서 먼저 함: 대기열은 Redis에 물어보는데, 트랜잭션 안에서 물으면
    // Redis가 느릴 때 DB 커넥션(풀 10개)과 회원 락을 쥔 채 기다려 대기열과 상관없는 요청까지 막음
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Long reserve(Long memberId, List<Long> seatIds) {

        if (new HashSet<>(seatIds).size() != seatIds.size()) {
            throw new BusinessException(ErrorCode.DUPLICATE_SEAT_SELECTION);
        }

        // 0. 회차 단위 관문 (여러 회차가 섞였으면 트랜잭션 안에서 MIXED_SCHEDULE_SEATS로 거절)
        //    - 예매 오픈 전이면 거절
        //    - 오픈 직후 대기열 운영 중이면, 대기열에서 입장한 회원만 통과
        // 회차 조회도 짧은 트랜잭션으로 끝내 커넥션을 바로 돌려줌 (트랜잭션 없이 읽으면 이 메서드가 끝날 때까지
        // 커넥션을 쥐고 있어, 아래 예매 트랜잭션이 커넥션을 하나 더 기다리다 동시 요청이 많으면 풀이 바닥남)
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        List<Schedule> schedules = readOnly.execute(status -> seatRepository.findSchedulesOfSeats(seatIds));
        if (schedules.size() == 1) {
            Schedule target = schedules.get(0);
            LocalDateTime now = LocalDateTime.now();
            if (target.isBeforeBookingOpen(now)) {
                throw new BusinessException(ErrorCode.BOOKING_NOT_OPEN,
                        "예매는 " + target.getBookingOpenAt().format(OPEN_AT_FORMAT) + "에 열립니다.");
            }
            bookingQueueService.assertAdmitted(target, memberId, now);
        }

        return new TransactionTemplate(transactionManager).execute(status -> reserveInTransaction(memberId, seatIds));
    }

    private Long reserveInTransaction(Long memberId, List<Long> seatIds) {

        // 같은 회원의 요청끼리만 줄을 세움 - 아래에서 세는 좌석 수가 동시에 보낸 다른 요청까지 반영되게 함.
        // MySQL은 트랜잭션의 첫 일반 조회 시점으로 데이터를 고정하므로(REPEATABLE READ), 다른 조회보다 먼저 잡아야 앞 요청의 예매가 보임
        Member member = memberRepository.findByIdWithLock(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));

        // 0-0. 요청을 나눠 보내 결제 없이 좌석을 쓸어 담지 못하게, 이미 잡은 좌석까지 더해 4석까지만 (회원 락 안에서 셈)
        List<Schedule> schedules = seatRepository.findSchedulesOfSeats(seatIds);
        if (schedules.size() == 1) {
            Schedule target = schedules.get(0);
            long heldSeats = reservationRepository.countActiveSeats(memberId, target.getId());
            if (heldSeats + seatIds.size() > MAX_SEATS_PER_SCHEDULE) {
                throw new BusinessException(ErrorCode.SEAT_LIMIT_EXCEEDED,
                        "한 회차에 최대 " + MAX_SEATS_PER_SCHEDULE + "석까지 예매할 수 있습니다. (이미 예매한 좌석 " + heldSeats + "석)");
            }
        }

        // 0-1. 이미 팔린 좌석이 섞여 있으면 락을 기다리지 않고 바로 거절.
        // 예매 오픈 때 한 좌석에 몰린 요청이 전부 락 앞에 줄을 서서, 어차피 실패할 요청도 앞 요청이 끝나길 하나씩 기다렸음.
        // 락 없는 읽기라 여기를 통과해도 아래 락 조회에서 다시 확인하므로 정확성은 락이 지킴 (여기선 확실히 실패할 요청만 걸러냄)
        if (seatRepository.countNotAvailable(seatIds, SeatStatus.AVAILABLE) > 0) {
            throw new BusinessException(ErrorCode.SEAT_ALREADY_RESERVED);
        }

        // 1. 좌석들을 id 오름차순으로 한 번에 잠금 - 겹치는 좌석을 동시에 고른 두 요청도 같은 순서로 락을 잡아 데드락 없음
        List<Seat> seats = seatRepository.findByIdInWithLock(seatIds);
        if (seats.size() != seatIds.size()) {
            throw new BusinessException(ErrorCode.SEAT_NOT_FOUND);
        }

        // 한 예약은 한 회차만 - 회차가 섞이면 결제·취소·공연 시작 판단 기준이 모호해짐
        // (같은 영속성 컨텍스트라 같은 회차는 같은 객체로 조회됨)
        Schedule schedule = seats.get(0).getSchedule();
        if (!seats.stream().allMatch(seat -> seat.getSchedule() == schedule)) {
            throw new BusinessException(ErrorCode.MIXED_SCHEDULE_SEATS);
        }

        // 공연이 이미 시작된 회차는 예매 불가 (취소 제한과 대칭 - 그렇지 않으면 취소도 안 되는 예약이 생김)
        if (schedule != null && !schedule.getStartTime().isAfter(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.SHOW_ALREADY_STARTED, "공연이 이미 시작되어 예매할 수 없습니다.");
        }

        // 2. 예매 생성 (좌석 하나라도 이미 예약됐으면 예외 -> 전체 롤백)
        Reservation reservation = Reservation.createReservation(member, seats);

        // 3. 저장 - 좌석 상태 변경·예약·티켓
        // 회차 잔여석은 따로 줄이지 않음: 좌석 상태에서 바로 세므로(SeatRepository.countBySchedulesAndStatus) 잠그는 건 고른 좌석 행뿐.
        // (예전엔 회차 행의 잔여석 카운터를 같이 줄여서, 서로 다른 좌석을 산 예매끼리도 그 행 하나 앞에 줄을 섰음)
        reservationRepository.saveAndFlush(reservation);

        return reservation.getId();
    }

    // 내 예매 목록 조회 (읽기 전용이라 클래스 기본 @Transactional(readOnly = true) 그대로 사용)
    public List<ReservationListDto> findMyReservations(Long memberId) {
        return reservationRepository.findWithDetailsByMemberId(memberId).stream()
                .map(ReservationListDto::new)
                .collect(Collectors.toList());
    }

    // 예매 단건 조회 - 예매 생성 응답의 Location이 가리키는 곳. 본인 예약만 조회 가능
    public ReservationListDto findMyReservation(Long memberId, Long reservationId) {
        Reservation reservation = reservationRepository.findWithDetailsById(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
        reservation.assertOwner(memberId);
        return new ReservationListDto(reservation);
    }

    // PaymentService.processPayment() 전용 진입점.
    // 긴 PG 통신을 시작하기 전에 예약을 PROCESSING으로 전환해, 그 사이 자동만료 스케줄러(PENDING만 대상)가
    // 결제 진행 중인 예약의 좌석을 회수해버리는 경쟁을 원천 차단한다.
    @Transactional
    public void beginPaymentProcessing(Long memberId, Long reservationId, int amount, String paymentKey, PgProvider pgProvider) {
        Reservation reservation = reservationRepository.findByIdWithLock(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));

        reservation.assertOwner(memberId);

        // 결제창 금액은 프론트가 정하므로 조작될 수 있음 -> PG 승인 전에 예약 금액과 같은지 확인
        if (reservation.getTotalPrice() != amount) {
            throw new BusinessException(ErrorCode.PAYMENT_AMOUNT_MISMATCH);
        }

        // 같은 결제 요청이 겹쳐 들어온 경우(더블클릭, 응답 전 재시도)는 '결제 불가'가 아니라 '진행 중'으로 알려줌
        // -> 화면은 실패 대신 잠시 뒤 결과를 확인하면 됨 (끝난 뒤 같은 요청은 PaymentService가 기존 결제를 돌려줌)
        if (reservation.getStatus() == ReservationStatus.PROCESSING) {
            throw new BusinessException(ErrorCode.PAYMENT_ALREADY_PROCESSING);
        }
        // 결제창에 오래 머무는 사이 자동 만료된 경우가 대표적. PG 승인 전에 막으므로 청구되지 않았다고 알려줄 수 있음
        if (reservation.getStatus() == ReservationStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE,
                    "예약이 취소되어 결제되지 않았습니다. 청구된 금액은 없습니다. 결제 없이 10분이 지나면 예약이 자동으로 취소되니, 좌석을 다시 선택해 주세요.");
        }
        if (reservation.getStatus() != ReservationStatus.PENDING) {
            throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
        }

        // reserve()/performCancel()과 대칭 - 공연 시작 이후에는 결제도 확정할 수 없어야
        // "시작 이후 확정된, 취소도 안 되는 예약"이 생기지 않는다
        if (reservation.isShowStarted()) {
            throw new BusinessException(ErrorCode.SHOW_ALREADY_STARTED, "공연이 이미 시작되어 결제를 진행할 수 없습니다.");
        }

        reservation.startPayment(paymentKey, pgProvider);
    }

    // PG 통신 실패 시 PROCESSING으로 전환했던 예약을 PENDING으로 되돌려 재시도/자동만료가 가능하게 한다.
    @Transactional
    public void revertProcessingToPending(Long reservationId) {
        reservationRepository.findByIdWithLock(reservationId)
                .filter(reservation -> reservation.getStatus() == ReservationStatus.PROCESSING)
                .ifPresent(Reservation::revertPayment);
    }

    // PG 통신 도중 서버가 죽거나 응답을 못 받으면 예약이 PROCESSING에 남음 - 취소(PROCESSING 거부)도 자동만료(PENDING만 대상)도 닿지 않음.
    // 결제 시작 후 cutoff가 지나도록 PROCESSING인 예약을 찾아, PaymentService가 PG에 물어보고 결론을 내게 함 (스케줄러 전용)
    @Transactional(readOnly = true)
    public List<StuckPayment> findStuckPayments(LocalDateTime cutoff) {
        List<Long> ids = reservationRepository.findIdsByStatusAndProcessingStartedAtBefore(ReservationStatus.PROCESSING, cutoff);
        return reservationRepository.findAllById(ids).stream()
                .map(reservation -> new StuckPayment(reservation.getId(), reservation.getMember().getId(),
                        reservation.getProcessingPaymentKey(), reservation.getProcessingPgProvider()))
                .toList();
    }

    // PG에서 승인되지 않았다고 확인된 예약을 PENDING으로 되돌림. 후보 조회 뒤 상태가 바뀌었을 수 있어 락을 잡고 재확인
    @Transactional
    public boolean revertStuckToPending(Long reservationId, LocalDateTime cutoff) {
        return reservationRepository.findByIdWithLock(reservationId)
                .filter(reservation -> reservation.getStatus() == ReservationStatus.PROCESSING
                        && reservation.getProcessingStartedAt().isBefore(cutoff))
                .map(reservation -> {
                    reservation.revertPayment();
                    return true;
                })
                .orElse(false);
    }

    // 환불이 필요한 예약인지 확인하고, 필요하면 얼마를 돌려줄지 계산 (결제가 완료된 예약이면 취소 전 PG 환불 통신이 필요함)
    // 외부 PG 통신을 트리거하기 전에 반드시 소유자 검증부터 해서, 타인의 reservationId로 남의 결제 환불을 유발하지 못하게 함.
    // 공연 시작 이후 취소나 이미 취소된 예약은 어차피 performCancel()에서 거부되므로, 되돌릴 수 없는 PG 환불 통신을
    // 먼저 내보내지 않도록 여기서도 미리 막는다(환불은 나갔는데 취소는 거부되는 상황 방지).
    // 환불할 결제가 있으면 환불 계획(paymentKey·결제한 PG·수수료 뺀 금액)을, 없으면 빈 값을 반환.
    // 돌려줄 돈이 있으면 PG에 보내기 전에 CANCELLING과 환불 금액을 저장함 - 응답이 끊기거나 서버가 죽어도 기록이 남아 recoverStuckRefunds가 이어서 처리
    @Transactional
    public Optional<RefundPlan> prepareRefund(Long memberId, Long reservationId) {
        Reservation reservation = reservationRepository.findByIdWithLock(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
        assertCancellable(reservation, memberId);
        Payment payment = reservation.getPayment();
        if (payment == null) {
            return Optional.empty();
        }
        RefundQuote quote = quoteRefund(reservation, payment, LocalDateTime.now());
        if (quote.refundAmount() > 0) {
            reservation.startCancelling(quote.refundAmount());
        }
        return Optional.of(new RefundPlan(payment.getPaymentKey(), payment.getPgProvider(), quote));
    }

    // PG가 환불을 거절했을 때(돈이 나가지 않음) 결제 완료 상태로 되돌려 다시 취소할 수 있게 함
    @Transactional
    public void revertCancellingToConfirmed(Long reservationId) {
        reservationRepository.findByIdWithLock(reservationId)
                .filter(reservation -> reservation.getStatus() == ReservationStatus.CANCELLING)
                .ifPresent(Reservation::revertCancelling);
    }

    // 환불 요청 후 cutoff가 지나도록 CANCELLING인 예약. PaymentService가 PG에 물어보고 결론을 냄 (스케줄러 전용)
    public List<StuckRefund> findStuckRefunds(LocalDateTime cutoff) {
        return reservationRepository.findStuckCancelling(cutoff).stream()
                .map(reservation -> new StuckRefund(reservation.getId(), reservation.getMember().getId(),
                        reservation.getPayment().getPaymentKey(), reservation.getPayment().getPgProvider(),
                        reservation.getPayment().getAmount(), reservation.getCancellingRefundAmount()))
                .toList();
    }

    // 지금 취소하면 얼마를 돌려받는지 미리 보기 (취소 확인 화면용). 실제 취소와 같은 계산
    public RefundQuote quoteCancel(Long memberId, Long reservationId) {
        Reservation reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
        assertCancellable(reservation, memberId);
        Payment payment = reservation.getPayment();
        return payment == null ? RefundQuote.nothingPaid() : quoteRefund(reservation, payment, LocalDateTime.now());
    }

    private void assertCancellable(Reservation reservation, Long memberId) {
        reservation.assertOwner(memberId);
        if (reservation.getStatus() == ReservationStatus.CANCELLING) {
            throw new BusinessException(ErrorCode.CANCEL_ALREADY_PROCESSING);
        }
        if (reservation.getStatus() == ReservationStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.RESERVATION_ALREADY_CANCELLED);
        }
        if (reservation.isShowStarted()) {
            throw new BusinessException(ErrorCode.SHOW_ALREADY_STARTED, "공연이 이미 시작되어 예약을 취소할 수 없습니다.");
        }
    }

    private RefundQuote quoteRefund(Reservation reservation, Payment payment, LocalDateTime now) {
        return CancelFeePolicy.quote(payment.getAmount(), reservation.getReservedAt(), reservation.showStartTime(), now);
    }

    // 예매 취소하기 (PG 환불 통신 없이 즉시 DB 상태만 취소 처리함)
    // 주의: 결제 완료된 예약을 이 메서드로 취소하면 실제 PG 환불 없이 조용히 CANCELLED 처리됨.
    // 컨트롤러 등 운영 경로에서는 반드시 PaymentService.processCancel()을 통해야 하며,
    // 이 메서드는 결제 자체가 없는 케이스를 다루는 테스트/내부 용도로만 사용할 것.
    @Transactional
    void cancelWithoutRefundCheck(Long memberId, Long reservationId) {
        performCancel(memberId, reservationId, true, null);
    }

    // PaymentService.processCancel() 전용 진입점.
    // findPaymentToRefund()로 환불 필요 여부를 확인한 시점과 여기서 실제 락을 잡는 시점 사이에
    // 결제가 새로 완료되는 경쟁 상황이 생길 수 있음 - 그 사이 결제가 생겼는데 PG 환불 통신을
    // 안 거쳤다면(refundHandled=false), 조용히 취소하지 않고 재시도를 요구한다.
    // refundedQuote: PG에 실제로 요청한 환불 내역 (환불할 결제가 없었으면 null). 결제 기록에도 이 금액을 그대로 남김
    @Transactional
    void cancelAfterRefundCheck(Long memberId, Long reservationId, RefundQuote refundedQuote) {
        performCancel(memberId, reservationId, refundedQuote != null, refundedQuote);
    }

    private void performCancel(Long memberId, Long reservationId, boolean refundHandled, RefundQuote refundedQuote) {

        Reservation reservation = reservationRepository.findByIdWithLock(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));

        reservation.assertOwner(memberId);

        if (reservation.getStatus() == ReservationStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.RESERVATION_ALREADY_CANCELLED);
        }

        // 결제 승인 통신이 진행 중(PROCESSING)인 예약을 취소해버리면, 이후 PG 통신이 성공해도
        // approve()가 상태 불일치로 거부해 "PG는 성공했는데 결제 기록이 없는" 상황이 생길 수 있음.
        // 이 락을 잡은 시점에 PROCESSING이면 취소를 거부해 결제 결과가 확정될 때까지 기다리게 함.
        if (reservation.getStatus() == ReservationStatus.PROCESSING) {
            throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        }

        boolean refunding = reservation.getStatus() == ReservationStatus.CANCELLING;
        if (refunding && !refundHandled) {
            throw new BusinessException(ErrorCode.CANCEL_ALREADY_PROCESSING);
        }

        Payment payment = reservation.getPayment();
        if (payment != null && !refundHandled) {
            throw new BusinessException(ErrorCode.PAYMENT_STATE_CHANGED);
        }

        // 공연 시작 이후에는 취소 불가 (findPaymentToRefund()에서도 조기 검사하지만, 그 사이 시간이
        // 흘러 공연이 막 시작됐을 수 있으므로 락을 잡은 시점에 다시 확인).
        // 환불을 요청한 뒤(CANCELLING)라면 이미 돈이 나갔으므로, 그사이 공연이 시작됐어도 취소를 끝까지 반영함
        if (!refunding && reservation.isShowStarted()) {
            throw new BusinessException(ErrorCode.SHOW_ALREADY_STARTED, "공연이 이미 시작되어 예약을 취소할 수 없습니다.");
        }

        List<Seat> seats = lockReservedSeats(reservation);

        releaseSeats(seats);

        // 결제가 완료된 예약이면 결제도 취소 처리 (환불 계산 없이 들어온 내부·테스트 경로는 지금 시점으로 계산)
        if (payment != null) {
            payment.cancel(refundedQuote != null ? refundedQuote : quoteRefund(reservation, payment, LocalDateTime.now()));
        }

        reservation.cancel();
    }

    // 결제 없이 일정 시간 이상 방치된 PENDING 예약들을 찾아 좌석을 회수 (스케줄러 전용, 소유자 검증/공연 시작 제한 없음)
    // - 후보 id를 expireChunkSize건씩 끊어 묶음마다 트랜잭션을 따로 엶: 락을 짧게 잡고, 좌석도 묶음 단위로 바로 돌아옴
    // - 한 묶음이 실패하면 그 묶음만 한 건씩 다시 처리해, 문제 있는 예약 하나 때문에 나머지 만료가 매번 통째로 롤백되지 않게 함
    // 바깥은 트랜잭션 없이 돌고(클래스 기본 readOnly 트랜잭션을 쓰지 않음) 묶음마다 TransactionTemplate으로 쓰기 트랜잭션을 엶
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int expireStalePendingReservations(LocalDateTime cutoff) {

        List<Long> candidateIds = reservationRepository.findIdsByStatusAndReservedAtBefore(ReservationStatus.PENDING, cutoff);
        int expiredCount = 0;
        for (int from = 0; from < candidateIds.size(); from += expireChunkSize) {
            expiredCount += expireIsolated(candidateIds.subList(from, Math.min(from + expireChunkSize, candidateIds.size())), cutoff);
        }
        return expiredCount;
    }

    private int expireIsolated(List<Long> reservationIds, LocalDateTime cutoff) {
        try {
            Integer expired = new TransactionTemplate(transactionManager).execute(status -> expirePendingChunk(reservationIds, cutoff));
            return expired == null ? 0 : expired;
        } catch (RuntimeException e) {
            if (reservationIds.size() == 1) {
                log.warn("예약(id={}) 자동 만료 실패 - 다음 주기에 다시 시도. 원인={}", reservationIds.get(0), e.toString());
                return 0;
            }
            log.warn("자동 만료 묶음({}건, id {}~) 실패 - 한 건씩 다시 처리. 원인={}", reservationIds.size(), reservationIds.get(0), e.toString());
            int expired = 0;
            for (Long reservationId : reservationIds) {
                expired += expireIsolated(List.of(reservationId), cutoff);
            }
            return expired;
        }
    }

    // 한 묶음: 예약 락 -> 상태 재확인 -> 좌석 락(묶음 전체 한 번) -> 회수. 락 순서는 예약 -> 좌석, 각각 id 오름차순 (취소 흐름과 같음)
    private int expirePendingChunk(List<Long> reservationIds, LocalDateTime cutoff) {
        // 후보 조회는 락 없이 했으므로, 실제 처리 직전에 락을 걸고 상태를 재확인 (그 사이 결제/취소가 먼저 끝났을 수 있음)
        // 후보를 id로만 받았기 때문에 여기서 엔티티가 처음 로딩되어, 재확인이 캐시된 옛 상태가 아닌 최신 상태로 이뤄짐
        // (그 사이 결제를 시작했다가 되돌려진 예약은 결제 시간이 다시 주어졌으므로 만료하지 않음)
        List<Reservation> pending = reservationRepository.findByIdInWithLock(reservationIds).stream()
                .filter(reservation -> reservation.isPaymentWindowOver(cutoff))
                .collect(Collectors.toList());
        if (pending.isEmpty()) {
            return 0;
        }

        // 예약마다 티켓을 지연 로딩하고 좌석 락을 따로 잡던 것(예약당 쿼리 2번)을 묶음당 한 번씩으로
        List<Long> seatIds = reservationRepository.findSeatIdsByReservationIds(
                pending.stream().map(Reservation::getId).collect(Collectors.toList()));
        List<Seat> seats = seatRepository.findByIdInWithLock(seatIds);
        if (seats.size() != seatIds.size()) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "예약의 좌석 정보가 올바르지 않습니다. 첫 예약 id=" + pending.get(0).getId());
        }

        releaseSeats(seats);
        for (Reservation reservation : pending) {
            reservation.cancel();
        }
        return pending.size();
    }

    // 예약에 속한 좌석들을 한 번에 비관적 락으로 조회
    private List<Seat> lockReservedSeats(Reservation reservation) {
        List<Long> seatIds = reservation.getTickets().stream()
                .map(ticket -> ticket.getSeat().getId())
                .collect(Collectors.toList());
        List<Seat> seats = seatRepository.findByIdInWithLock(seatIds);
        if (seats.size() != seatIds.size()) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "예약의 좌석 정보가 올바르지 않습니다. reservationId=" + reservation.getId());
        }
        return seats;
    }

    // 좌석을 다시 예매 가능 상태로 되돌림 (잔여석은 좌석 상태에서 세므로 따로 복구할 카운터 없음)
    private void releaseSeats(List<Seat> seats) {
        for (Seat seat : seats) {
            seat.release();
        }
    }
}
