package com.example.dongri.inmyticket.service;

import com.example.dongri.inmyticket.domain.PgProvider;

// 환불 결과를 모른 채 CANCELLING에 남은 예약. refundAmount는 처음 요청할 때 정한 금액 (수수료를 다시 계산하지 않음)
public record StuckRefund(Long reservationId, Long memberId, String paymentKey, PgProvider pgProvider,
        int paidAmount, int refundAmount) {
}
