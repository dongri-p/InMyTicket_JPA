package com.example.dongri.inmyticket.service;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;

// PG 승인 요청을 동시에 보내는 수를 우리가 직접 제한함.
// 제한이 없으면 WebClient 연결 풀(최대 500, 대기 줄 1000)에서 줄을 서다 거절되는데, 그건 PG에 보내지도 않은 요청인데도
// 통신 오류처럼 보여 "결과 모름(PROCESSING)"으로 남았음 (실험 5, perf/results/pg-*.txt).
// 여기서 자리를 못 얻으면 PG에 보내기 전이 확실하므로 예약을 건드리지 않고 PG_BUSY로 바로 돌려보낼 수 있음
@Component
public class PgApprovalGate {

    private final Semaphore slots;
    private final long waitMillis;

    public PgApprovalGate(@Value("${payment.pg-max-concurrent-approvals:450}") int maxConcurrent,
            @Value("${payment.pg-approval-wait-ms:10000}") long waitMillis) {
        this.slots = new Semaphore(maxConcurrent, true);   // 먼저 기다린 사람부터
        this.waitMillis = waitMillis;
    }

    public static PgApprovalGate unlimited() {
        return new PgApprovalGate(Integer.MAX_VALUE, 0);
    }

    // 자리를 얻으면 반납용 핸들을, 기다려도 없으면 PG_BUSY
    public Slot enter() {
        boolean acquired;
        try {
            acquired = slots.tryAcquire(waitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.PG_BUSY);
        }
        if (!acquired) {
            throw new BusinessException(ErrorCode.PG_BUSY);
        }
        return slots::release;
    }

    public interface Slot extends AutoCloseable {
        @Override
        void close();
    }
}
