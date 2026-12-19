package com.example.dongri.inmyticket.external;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.PgProvider;

import lombok.extern.slf4j.Slf4j;

// 인증 없이 바로 승인되는 데모 결제 (실제 청구 없음, PG 네트워크 지연만 재현).
// 토스 테스트 결제는 본인 카드 인증이 필요해서, 방문자가 부담 없이 예매 흐름을 체험할 수 있게 함께 둠.
// 동시성·커넥션 점유 테스트가 "PG 통신 중"인 1.5초 구간에 기대므로 지연 값은 유지
@Slf4j
@Component
public class DemoPgClient implements PgClient {

    private static final long SIMULATED_LATENCY_MS = 1500;

    @Override
    public PgProvider provider() {
        return PgProvider.DEMO;
    }

    @Override
    public void approve(String paymentKey, String orderId, int amount) {
        simulateNetworkCall("데모 결제 승인 완료.", "결제 통신 중 오류가 발생했습니다.");
    }

    @Override
    public void cancel(String paymentKey, String reason, Integer cancelAmount) {
        simulateNetworkCall("데모 결제 취소(환불) 완료.", "환불 통신 중 오류가 발생했습니다.");
    }

    // 데모 승인은 PG 없이 서버 안에서 끝나 조회할 거래가 없음. 결제 기록이 남기 전에 끊겼다면 청구된 돈도 없음
    @Override
    public boolean isApproved(String paymentKey) {
        return false;
    }

    // 데모 환불도 조회할 거래가 없음. 환불되지 않은 것으로 답하면 복구가 환불을 다시 요청해 마무리함 (실제 돈이 없어 두 번 해도 같음)
    @Override
    public Optional<Integer> findRefundedAmount(String paymentKey) {
        return Optional.empty();
    }

    private void simulateNetworkCall(String successLogMessage, String failureMessage) {
        try {
            Thread.sleep(SIMULATED_LATENCY_MS);
            log.info(successLogMessage);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.PG_UNAVAILABLE, failureMessage, e);
        }
    }
}
