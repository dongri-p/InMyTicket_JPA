package com.example.dongri.inmyticket.service;

import java.time.LocalDateTime;

import com.example.dongri.inmyticket.domain.Schedule;

// 대기열이 회차에서 보는 것은 id와 예매 오픈 시각뿐 - 폴링 경로가 엔티티를 매번 읽지 않고 이것만 캐시해 둠
public record QueueOpening(Long scheduleId, LocalDateTime bookingOpenAt) {

    public static QueueOpening of(Schedule schedule) {
        return new QueueOpening(schedule.getId(), schedule.getBookingOpenAt());
    }

    public boolean isBeforeOpen(LocalDateTime now) {
        return bookingOpenAt != null && now.isBefore(bookingOpenAt);
    }
}
