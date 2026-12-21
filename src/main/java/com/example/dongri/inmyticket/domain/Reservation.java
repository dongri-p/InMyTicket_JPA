package com.example.dongri.inmyticket.domain;


import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

// 상태는 아래 메서드로만 바뀜 (setter 없음): PENDING -> PROCESSING -> CONFIRMED -> CANCELLING -> CANCELLED
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Reservation {
    
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "reservation_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "member_id")
    private Member member;

    private int totalPrice;

    @Enumerated(EnumType.STRING)
    private ReservationStatus status;

    private LocalDateTime reservedAt;

    // PROCESSING으로 전환된 시각 - PG 통신 중 서버가 죽어 PROCESSING에 고착된 예약을 찾는 기준.
    // reservedAt(예약 시각)을 기준으로 삼으면 예약 직후가 아니라 늦게 결제를 시작한 진행 중인 건까지 되돌릴 수 있어 따로 둠
    private LocalDateTime processingStartedAt;

    // 승인 요청 중인 결제. 응답을 못 받고 끝나면 이 키로 PG에 승인 여부를 물음 (요청 전에 저장해야 서버가 죽어도 남음)
    private String processingPaymentKey;

    // 결제를 시작했다가 승인되지 않아 PENDING으로 되돌린 시각. 자동 만료는 예약 시각과 이 시각 중 늦은 쪽을 기준으로 셈
    // (예약 9분 뒤 결제를 시작해 복구 스케줄러가 5분 뒤 되돌리면, 예약 시각 기준으론 되돌리자마자 만료돼 다시 결제할 틈이 없었음)
    private LocalDateTime paymentRevertedAt;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private PgProvider processingPgProvider;

    // 환불 요청을 시작한 시각과 그때 정한 환불 금액. PG에 보내기 전에 저장해야 응답을 못 받거나 서버가 죽어도 이어서 처리할 수 있고,
    // 나중에 다시 처리해도 수수료를 새로 계산하지 않아 PG의 실제 환불액과 같음
    private LocalDateTime cancellingStartedAt;

    private Integer cancellingRefundAmount;

    @OneToMany(mappedBy = "reservation", cascade = CascadeType.ALL)
    private List<Ticket> tickets = new ArrayList<>();

    @OneToOne(mappedBy = "reservation", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    private Payment payment;

    // 좌석마다 티켓 1장씩, 총액은 좌석 가격의 합
    // 좌석 하나라도 이미 예약됐으면 seat.reserve()에서 예외 -> 호출 트랜잭션 전체 롤백 (일부 좌석만 예약되지 않음)
    public static Reservation createReservation(Member member, List<Seat> seats) {
        Reservation reservation = new Reservation();
        reservation.member = member;
        reservation.status = ReservationStatus.PENDING;
        reservation.reservedAt = LocalDateTime.now();

        int totalPrice = 0;
        for (Seat seat : seats) {
            seat.reserve();
            totalPrice += seat.getPrice();

            Ticket ticket = new Ticket();
            ticket.setReservation(reservation);
            ticket.setSeat(seat);
            reservation.getTickets().add(ticket);
        }
        reservation.totalPrice = totalPrice;

        return reservation;
    }

    // PG에 승인을 요청하기 직전 상태로 전환. 요청 전에 결제 키를 남겨야 서버가 죽어도 승인 여부를 물을 수 있음
    public void startPayment(String paymentKey, PgProvider pgProvider) {
        requireStatus(ReservationStatus.PENDING);
        status = ReservationStatus.PROCESSING;
        processingStartedAt = LocalDateTime.now();
        processingPaymentKey = paymentKey;
        processingPgProvider = pgProvider;
    }

    // 승인된 돈이 없다고 확인돼 다시 결제하거나 자동 만료될 수 있게 되돌림
    public void revertPayment() {
        requireStatus(ReservationStatus.PROCESSING);
        status = ReservationStatus.PENDING;
        paymentRevertedAt = LocalDateTime.now();
        processingStartedAt = null;
        processingPaymentKey = null;
        processingPgProvider = null;
    }

    // 결제 없이 결제 시간이 지난 예약인지 (cutoff = 지금 - 결제 제한 시간)
    public boolean isPaymentWindowOver(LocalDateTime cutoff) {
        return status == ReservationStatus.PENDING && reservedAt.isBefore(cutoff)
                && (paymentRevertedAt == null || paymentRevertedAt.isBefore(cutoff));
    }

    public void confirm() {
        requireStatus(ReservationStatus.PENDING, ReservationStatus.PROCESSING);
        status = ReservationStatus.CONFIRMED;
    }

    // 승인 요청 중(PROCESSING)에는 취소할 수 없음 - 돈이 나갔는데 예약이 없는 상태가 됨
    public void cancel() {
        requireStatus(ReservationStatus.PENDING, ReservationStatus.CONFIRMED, ReservationStatus.CANCELLING);
        status = ReservationStatus.CANCELLED;
        clearCancelling();
    }

    // 서비스가 먼저 확인해 알맞은 에러 코드로 거절하므로, 여기 걸리면 확인을 빠뜨린 코드 오류
    private void requireStatus(ReservationStatus... allowed) {
        if (!List.of(allowed).contains(status)) {
            throw new IllegalStateException("예약(id=" + id + ")은 " + status + " 상태라 바꿀 수 없습니다. 가능한 상태=" + List.of(allowed));
        }
    }

    // PG에 환불을 요청하기 직전 상태로 전환 (결제 완료된 예약만)
    public void startCancelling(int refundAmount) {
        requireStatus(ReservationStatus.CONFIRMED);
        status = ReservationStatus.CANCELLING;
        cancellingStartedAt = LocalDateTime.now();
        cancellingRefundAmount = refundAmount;
    }

    // PG가 환불을 거절해 돈이 나가지 않았으므로 결제 완료 상태로 되돌림
    public void revertCancelling() {
        requireStatus(ReservationStatus.CANCELLING);
        status = ReservationStatus.CONFIRMED;
        clearCancelling();
    }

    private void clearCancelling() {
        cancellingStartedAt = null;
        cancellingRefundAmount = null;
    }

    // 본인 예약이 아니면 접근 거부 (취소/결제 승인에서 공통으로 사용)
    public void assertOwner(Long memberId) {
        if (!this.member.getId().equals(memberId)) {
            throw new BusinessException(ErrorCode.NOT_RESERVATION_OWNER);
        }
    }

    // 공연 시작 시각 (한 예약은 한 회차 좌석만 묶으므로 첫 좌석의 회차 기준)
    public LocalDateTime showStartTime() {
        return tickets.get(0).getSeat().getSchedule().getStartTime();
    }

    // 예약된 좌석이 속한 공연이 이미 시작됐는지 여부 (취소/결제 승인에서 공통으로 사용)
    public boolean isShowStarted() {
        LocalDateTime now = LocalDateTime.now();
        return tickets.stream()
                .map(ticket -> ticket.getSeat().getSchedule())
                .filter(Objects::nonNull)
                .anyMatch(schedule -> !schedule.getStartTime().isAfter(now));
    }
}
