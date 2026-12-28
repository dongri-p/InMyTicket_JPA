package com.example.dongri.inmyticket.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

// 새로 등록된 공연을 매일 새벽 KOPIS에서 받아옴 (이미 저장된 공연은 건너뜀).
// 기동 시 동기화는 DB가 비어 있을 때만 하므로, 이 작업이 없으면 관리자가 직접 동기화해야 새 공연이 들어옴
@Component
@RequiredArgsConstructor
public class PerformanceSyncScheduler {

    private final PerformanceService performanceService;

    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    public void syncDaily() {
        performanceService.syncPerformances();
    }
}
