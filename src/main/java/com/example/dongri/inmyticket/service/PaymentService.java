package com.example.dongri.inmyticket.service;

import com.example.dongri.inmyticket.api.dto.PaymentDto;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.Payment;
import com.example.dongri.inmyticket.domain.PaymentStatus;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.RefundQuote;
import com.example.dongri.inmyticket.domain.Reservation;
import com.example.dongri.inmyticket.external.PgClient;
import com.example.dongri.inmyticket.repository.PaymentRepository;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
// 클래스 위에 @Transactional이 없는게 핵심 최적화
public class PaymentService {

    private final PaymentApprovalService paymentApprovalService;
    private final ReservationService reservationService;
    private final Map<PgProvider, PgClient> pgClients = new EnumMap<>(PgProvider.class);
    private final PaymentRepository paymentRepository;
    private final PgApprovalGate pgApprovalGate;

    // 등록된 PG(토스, 데모)를 종류별로 찾아 쓸 수 있게 모아 둠
    @Autowired
    public PaymentService(PaymentApprovalService paymentApprovalService, ReservationService reservationService,
            List<PgClient> pgClients, PaymentRepository paymentRepository, PgApprovalGate pgApprovalGate) {
        this.paymentApprovalService = paymentApprovalService;
        this.reservationService = reservationService;
        pgClients.forEach(pgClient -> this.pgClients.put(pgClient.provider(), pgClient));
        this.paymentRepository = paymentRepository;
        this.pgApprovalGate = pgApprovalGate;
    }

    // 동시 승인 제한 없이 쓰는 단위 테스트용
    public PaymentService(PaymentApprovalService paymentApprovalService, ReservationService reservationService,
            List<PgClient> pgClients, PaymentRepository paymentRepository) {
        this(paymentApprovalService, reservationService, pgClients, paymentRepository, PgApprovalGate.unlimited());
    }

    private PgClient pgClient(PgProvider provider) {
        PgClient pgClient = pgClients.get(provider);
        if (pgClient == null) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PAYMENT_PROVIDER);
        }
        return pgClient;
    }

    // 같은 paymentKey로 기록된 결제가 있으면: 같은 예약·금액의 완료된 결제면 그 id, 다른 예약에 쓰인 키면 거절.
    // PG 승인 전에 확인해야 함 - 늦게 확인하면 다른 예약으로 PG 승인이 먼저 나가고 DB unique 제약에서야 막힘
    private Optional<Long> findCompletedPayment(Long memberId, Long reservationId, String paymentKey, int amount) {
        return paymentRepository.findWithReservationByPaymentKey(paymentKey).map(payment -> {
            Reservation reservation = payment.getReservation();
            reservation.assertOwner(memberId);
            if (!reservation.getId().equals(reservationId) || payment.getAmount() != amount) {
                throw new BusinessException(ErrorCode.PAYMENT_KEY_REUSED);
            }
            // 환불된 결제를 같은 키로 다시 승인하려는 경우
            if (payment.getStatus() != PaymentStatus.COMPLETED) {
                throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
            }
            return payment.getId();
        });
    }

    // 결제 단건 조회 - 결제 생성 응답의 Location이 가리키는 곳. 본인 예약의 결제만 조회 가능
    @Transactional(readOnly = true)
    public PaymentDto findMyPayment(Long memberId, Long paymentId) {
        Payment payment = paymentRepository.findWithReservationById(paymentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
        payment.getReservation().assertOwner(memberId);
        return new PaymentDto(payment);
    }

    // 결제창 주문번호 규칙. 프론트가 "imt-{예약ID}-{임의값}"으로 만들고, 서버는 이 예약의 주문번호인지 확인
    // (임의값을 붙이는 건 결제창을 닫고 다시 결제할 때도 주문번호가 겹치지 않게 하려는 것)
    public static String orderIdPrefix(Long reservationId) {
        return "imt-" + reservationId + "-";
    }

    // 외부 PG사 결제 승인 요청 껍데기 메서드
    public Long processPayment(Long memberId, Long reservationId, PgProvider provider,
            String paymentKey, String orderId, int amount) {

        PgClient pgClient = pgClient(provider);

        if (!orderId.startsWith(orderIdPrefix(reservationId))) {
            throw new BusinessException(ErrorCode.ORDER_ID_MISMATCH);
        }

        // 멱등성: 같은 paymentKey로 이미 끝난 결제면 PG를 다시 부르지 않고 그 결제를 그대로 돌려줌.
        // 승인은 됐는데 응답을 못 받은 클라이언트가 재시도해도(타임아웃, 새로고침) 실패로 보이지 않게 하려는 것.
        // 토스에서 paymentKey 하나가 결제 한 건이라 별도 Idempotency-Key 헤더 대신 이 값을 멱등성 키로 씀
        Optional<Long> alreadyPaid = findCompletedPayment(memberId, reservationId, paymentKey, amount);
        if (alreadyPaid.isPresent()) {
            return alreadyPaid.get();
        }

        // PG 승인 자리부터 얻음. 몰려서 못 얻으면 예약을 PROCESSING으로 바꾸기 전에 PG_BUSY로 끝남 (청구 없음, 바로 재시도 가능)
        try (PgApprovalGate.Slot slot = pgApprovalGate.enter()) {
            return approveWithPg(memberId, reservationId, provider, pgClient, paymentKey, orderId, amount);
        }
    }

    private Long approveWithPg(Long memberId, Long reservationId, PgProvider provider, PgClient pgClient,
            String paymentKey, String orderId, int amount) {
        // 0. 긴 PG 통신에 들어가기 전, 예약을 PROCESSING으로 전환해 자동만료 스케줄러가
        // 결제 진행 중인 예약을 건드리지 못하게 함. 결제창 금액이 예약 금액과 같은지도 여기서 확인
        reservationService.beginPaymentProcessing(memberId, reservationId, amount, paymentKey, provider);

        // 1. 외부 결제 대행사(PG) 승인 요청 - 거절이면 승인된 돈이 없으므로 PENDING으로만 되돌림.
        // 타임아웃처럼 결과를 모르면 돈이 빠져나갔을 수 있어 PROCESSING으로 두고, recoverStuckPayments가 PG에 물어 결론을 냄
        // (PENDING으로 되돌리면 승인됐어도 예약이 자동만료돼 돈만 나가고 좌석을 잃음)
        try {
            pgClient.approve(paymentKey, orderId, amount);
        } catch (BusinessException e) {
            if (e.getErrorCode() == ErrorCode.PG_UNAVAILABLE) {
                log.warn("예약(id={}) 결제 승인 결과를 알 수 없어 PROCESSING으로 두고 나중에 확인합니다.", reservationId);
                throw new BusinessException(ErrorCode.PAYMENT_RESULT_UNKNOWN, ErrorCode.PAYMENT_RESULT_UNKNOWN.getMessage(), e);
            }
            revertToPendingOrLog(reservationId);
            throw e;
        } catch (RuntimeException e) {
            revertToPendingOrLog(reservationId);
            throw e;
        }

        // 2. 외부 승인이 성공하면, 진짜 DB를 업데이트하는 '짧은 트랜잭션 서비스'를 호출
        try {
            return paymentApprovalService.approve(memberId, reservationId, paymentKey, provider);
        } catch (RuntimeException e) {
            // PG에서는 승인(돈이 빠져나감)됐는데 DB 반영이 실패하면 결제 기록 없이 청구만 남음.
            // 분산 트랜잭션으로 묶을 수 없으므로 PG 승인 취소로 되돌리는 보상 처리를 먼저 수행
            if (compensatePgApproval(pgClient, reservationId, paymentKey)) {
                revertToPendingOrLog(reservationId);
            }
            throw e;
        }
    }

    // cutoff가 지나도록 PROCESSING인 예약을 PG에 물어 정리 (스케줄러 전용). 처리한 건수를 돌려줌
    // PG 통신은 트랜잭션 밖에서 함. 한 건이 실패해도 나머지는 계속하고, 실패한 건은 PROCESSING으로 남아 다음 주기에 다시 물음
    public int recoverStuckPayments(LocalDateTime cutoff) {
        int recoveredCount = 0;
        for (StuckPayment stuck : reservationService.findStuckPayments(cutoff)) {
            try {
                if (recoverStuckPayment(stuck, cutoff)) {
                    recoveredCount++;
                }
            } catch (RuntimeException e) {
                log.warn("예약(id={}) 결제 승인 여부를 확인하지 못해 다음에 다시 확인합니다. 원인={}", stuck.reservationId(), e.getMessage());
            }
        }
        return recoveredCount;
    }

    private boolean recoverStuckPayment(StuckPayment stuck, LocalDateTime cutoff) {
        // 결제 키가 없으면 이 정보를 저장하기 전에 시작한 결제라 물어볼 수 없음 -> 전처럼 결제 기록이 없으면 미승인으로 봄
        if (stuck.paymentKey() == null || !pgClient(stuck.pgProvider()).isApproved(stuck.paymentKey())) {
            return reservationService.revertStuckToPending(stuck.reservationId(), cutoff);
        }
        try {
            paymentApprovalService.approve(stuck.memberId(), stuck.reservationId(), stuck.paymentKey(), stuck.pgProvider());
            log.warn("예약(id={}) 응답을 못 받은 결제가 PG에서 승인된 것을 확인해 예매를 확정했습니다.", stuck.reservationId());
        } catch (RuntimeException e) {
            // 승인됐는데 확정할 수 없음(그사이 공연 시작 등) -> 일반 결제와 똑같이 승인을 취소하고 되돌림
            if (compensatePgApproval(pgClient(stuck.pgProvider()), stuck.reservationId(), stuck.paymentKey())) {
                revertToPendingOrLog(stuck.reservationId());
            }
        }
        return true;
    }

    // 승인 후 DB 반영에 실패한 PG 결제를 취소하는 보상 처리. 예약을 되돌려도 되면 true.
    // 취소까지 실패하면 false -> 되돌리지 않고 PROCESSING으로 둬서 recoverStuckPayments가 다시 처리하게 함
    // (되돌리면 예약이 자동만료돼 승인된 돈을 다시 찾아갈 길이 없어짐)
    private boolean compensatePgApproval(PgClient pgClient, Long reservationId, String paymentKey) {
        // 이미 다른 결제로 기록된 paymentKey라면(중복 키 재사용 등으로 approve()가 unique 제약에 걸린 경우)
        // 그 키를 취소하면 정상 완료된 남의 결제를 환불해버리게 되므로 보상하지 않음.
        // (실제 PG는 이미 처리된 키의 승인 요청을 PG 단계에서 거절하므로 여기까지 오지 않음)
        if (paymentRepository.existsByPaymentKey(paymentKey)) {
            log.warn("예약(id={}) 결제 실패 - paymentKey가 이미 다른 결제로 기록되어 있어 PG 승인 취소를 생략합니다.", reservationId);
            return true;
        }
        try {
            pgClient.cancel(paymentKey, "결제 반영 실패로 승인 취소", null);
            log.warn("예약(id={}) 결제 DB 반영 실패로 PG 승인을 취소(보상)했습니다.", reservationId);
            return true;
        } catch (RuntimeException cancelFailure) {
            // 원래 실패 원인을 가리지 않도록 예외는 삼킴. 예약은 PROCESSING으로 남아 스케줄러가 다시 시도
            log.error("예약(id={}) PG 승인 취소(보상)에 실패해 나중에 다시 처리합니다. paymentKey={}",
                    reservationId, paymentKey, cancelFailure);
            return false;
        }
    }

    // PG 통신 실패든 approve() 내부 오류든, PROCESSING에 갇힌 채로 남으면
    // 취소도(PROCESSING 거부) 자동만료도(PENDING만 대상) 닿지 않는 회수 불가 상태가 되므로
    // 실패 시 항상 PENDING으로 되돌려 재시도/자동만료가 가능하게 함
    private void revertToPendingOrLog(Long reservationId) {
        try {
            reservationService.revertProcessingToPending(reservationId);
        } catch (RuntimeException revertFailure) {
            // 되돌리기 자체가 실패하면(락 경합 등) 예약이 PROCESSING에 그대로 고착될 수 있음.
            // 원래 실패 원인을 덮어쓰지 않도록 여기서 삼키고, 고착 가능성을 로그로 남김
            // (고착된 예약은 ReservationExpirationScheduler가 일정 시간 후 PENDING으로 복구)
            log.error("예약(id={})을 PENDING으로 되돌리는 데 실패했습니다. PROCESSING 상태로 고착되었을 수 있어 수동 확인이 필요합니다.",
                    reservationId, revertFailure);
        }
    }

    // 예약 취소 시 결제가 완료된 상태라면 PG 환불 통신 이후 취소 반영
    public void processCancel(Long memberId, Long reservationId) {

        Optional<RefundPlan> refund = reservationService.prepareRefund(memberId, reservationId);

        // 1. 결제했던 PG로, 취소 수수료를 뺀 금액만 환불 요청 (돌려줄 금액이 0원이면 PG를 부르지 않음 - 0원 좌석)
        refund.filter(plan -> plan.quote().refundAmount() > 0)
                .ifPresent(plan -> requestRefund(reservationId, plan));

        // 2. 외부 환불 통신이 성공하면(혹은 환불할 결제가 없으면), 진짜 DB를 업데이트하는 '짧은 트랜잭션 서비스'를 호출.
        // 확인 시점 이후 결제가 새로 완료됐다면(환불 대상이 없었는데 실제로는 결제가 생김) 조용히 넘어가지 않고
        // cancelAfterRefundCheck가 재시도를 요구하는 예외를 던짐
        reservationService.cancelAfterRefundCheck(memberId, reservationId, refund.map(RefundPlan::quote).orElse(null));
    }

    // prepareRefund가 CANCELLING과 환불 금액을 이미 저장한 상태.
    // PG가 거절하면 돈이 나가지 않았으므로 결제 완료로 되돌리고, 결과를 모르면 CANCELLING으로 두어 recoverStuckRefunds가 결론을 냄
    private void requestRefund(Long reservationId, RefundPlan plan) {
        try {
            pgClient(plan.pgProvider()).cancel(plan.paymentKey(),
                    "고객 예매 취소 (" + plan.quote().reason() + ")", plan.quote().refundAmount());
        } catch (BusinessException e) {
            if (e.getErrorCode() == ErrorCode.PG_UNAVAILABLE) {
                log.warn("예약(id={}) 환불 결과를 알 수 없어 CANCELLING으로 두고 나중에 확인합니다.", reservationId);
                throw new BusinessException(ErrorCode.REFUND_RESULT_UNKNOWN, ErrorCode.REFUND_RESULT_UNKNOWN.getMessage(), e);
            }
            reservationService.revertCancellingToConfirmed(reservationId);
            throw e;
        }
    }

    // cutoff가 지나도록 CANCELLING인 예약을 PG에 물어 정리 (스케줄러 전용). 처리한 건수를 돌려줌
    // 한 건이 실패해도 나머지는 계속하고, 실패한 건은 CANCELLING으로 남아 다음 주기에 다시 물음
    public int recoverStuckRefunds(LocalDateTime cutoff) {
        int recoveredCount = 0;
        for (StuckRefund stuck : reservationService.findStuckRefunds(cutoff)) {
            try {
                recoverStuckRefund(stuck);
                recoveredCount++;
            } catch (RuntimeException e) {
                log.warn("예약(id={}) 환불 여부를 확인하지 못해 다음에 다시 확인합니다. 원인={}", stuck.reservationId(), e.getMessage());
            }
        }
        return recoveredCount;
    }

    private void recoverStuckRefund(StuckRefund stuck) {
        PgClient pgClient = pgClient(stuck.pgProvider());
        Optional<Integer> refundedAtPg = pgClient.findRefundedAmount(stuck.paymentKey());
        if (refundedAtPg.isEmpty()) {
            // 환불 요청이 PG에 닿지 않음 -> 처음 정한 금액으로 다시 요청 (그사이 수수료 구간이 바뀌어도 고객이 확인한 금액 그대로)
            try {
                pgClient.cancel(stuck.paymentKey(), "고객 예매 취소 (재요청)", stuck.refundAmount());
            } catch (BusinessException e) {
                if (e.getErrorCode() == ErrorCode.PAYMENT_REJECTED) {
                    log.error("예약(id={}) 환불을 PG가 거절해 결제 완료로 되돌립니다. 원인={}", stuck.reservationId(), e.getMessage());
                    reservationService.revertCancellingToConfirmed(stuck.reservationId());
                    return;
                }
                throw e;
            }
        }
        // 기록은 항상 PG에서 실제로 환불된 금액을 따름
        int refunded = refundedAtPg.orElse(stuck.refundAmount());
        if (refunded != stuck.refundAmount()) {
            log.error("예약(id={}) PG 환불액({})이 요청한 금액({})과 달라 PG 기준으로 기록합니다.",
                    stuck.reservationId(), refunded, stuck.refundAmount());
        }
        reservationService.cancelAfterRefundCheck(stuck.memberId(), stuck.reservationId(),
                RefundQuote.refunded(stuck.paidAmount(), refunded));
        log.warn("예약(id={}) 응답을 못 받은 환불을 확인해 취소를 마무리했습니다.", stuck.reservationId());
    }
}
