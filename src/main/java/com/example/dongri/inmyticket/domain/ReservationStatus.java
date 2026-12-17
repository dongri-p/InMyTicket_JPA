package com.example.dongri.inmyticket.domain;

public enum ReservationStatus {
    PENDING,
    PROCESSING,  // 결제 승인 요청 중 (결과를 모르면 이 상태로 남고 스케줄러가 PG에 물어 정리)
    CONFIRMED,
    CANCELLING,  // 환불 요청 중 (결과를 모르면 이 상태로 남고 스케줄러가 PG에 물어 정리)
    CANCELLED
}
