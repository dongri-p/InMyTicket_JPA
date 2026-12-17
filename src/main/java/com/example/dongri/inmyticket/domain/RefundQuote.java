package com.example.dongri.inmyticket.domain;

// 취소 시점에 계산한 환불 내역. 결제 금액(paidAmount)에서 수수료(cancelFee)를 뺀 refundAmount만 PG로 돌려줌
public record RefundQuote(int paidAmount, int feeRate, int cancelFee, int refundAmount, String reason) {

    // PG에서 실제로 환불된 금액으로 만든 내역 (환불 결과를 나중에 확인했을 때)
    public static RefundQuote refunded(int paidAmount, int refundAmount) {
        int cancelFee = paidAmount - refundAmount;
        int feeRate = paidAmount == 0 ? 0 : (int) (cancelFee * 100L / paidAmount);
        return new RefundQuote(paidAmount, feeRate, cancelFee, refundAmount, "환불 결과 확인");
    }

    // 결제 전 예약 - 돌려줄 돈도 수수료도 없음
    public static RefundQuote nothingPaid() {
        return new RefundQuote(0, 0, 0, 0, "결제 전이라 환불할 금액이 없습니다.");
    }
}
