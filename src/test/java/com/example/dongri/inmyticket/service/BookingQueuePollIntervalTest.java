package com.example.dongri.inmyticket.service;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// 대기 화면이 다음에 순번을 물어볼 간격: 예상 대기가 길수록 길게, 입장 직전에는 2초
class BookingQueuePollIntervalTest {

    @Test
    @DisplayName("예상 대기 10초 이하는 2초, 60초 이하는 5초, 그보다 길면 10초 뒤에 다시 물어본다")
    void nextPollSeconds_byEstimatedWait() {
        Assertions.assertEquals(2, BookingQueueService.nextPollSeconds(1));
        Assertions.assertEquals(2, BookingQueueService.nextPollSeconds(10));
        Assertions.assertEquals(5, BookingQueueService.nextPollSeconds(11));
        Assertions.assertEquals(5, BookingQueueService.nextPollSeconds(60));
        Assertions.assertEquals(10, BookingQueueService.nextPollSeconds(61));
        Assertions.assertEquals(10, BookingQueueService.nextPollSeconds(5_000));
    }

    @Test
    @DisplayName("간격은 남은 예상 대기보다 길지 않아 입장 시점을 건너뛰지 않는다 (10초 넘는 대기에서만 5·10초)")
    void nextPollSeconds_neverLongerThanWaitBeyondFront() {
        for (long wait = 11; wait <= 1_000; wait++) {
            Assertions.assertTrue(BookingQueueService.nextPollSeconds(wait) < wait, "wait=" + wait);
        }
    }
}
