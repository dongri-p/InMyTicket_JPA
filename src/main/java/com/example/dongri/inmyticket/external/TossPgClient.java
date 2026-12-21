package com.example.dongri.inmyticket.external;

import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

// 토스페이먼츠 결제 승인/취소 API 연동 (테스트 키를 쓰면 결제창·승인 과정은 실제와 같고 청구만 되지 않음).
// 결제창은 프론트에서 띄우고, 서버는 결제창이 돌려준 paymentKey·orderId·amount로 최종 승인(confirm)만 함.
// 승인 요청을 서버에서 해야 금액을 프론트가 조작해도 예약 금액과 비교해 막을 수 있음
@Slf4j
@Component
public class TossPgClient implements PgClient {

    // 토스 권장 승인 응답 대기 시간은 길게 잡혀 있어서 넉넉히 둠. 넘기면 승인 여부를 모르는 상태로 보고 나중에 조회함
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Set<String> RESULT_UNDECIDED_CODES = Set.of(
            "IDEMPOTENT_REQUEST_PROCESSING", "ALREADY_CANCELED_PAYMENT", "ALREADY_PROCESSED_PAYMENT");

    public static final int DEFAULT_MAX_CONNECTIONS = 1000;

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final ConnectionProvider connectionProvider;

    public TossPgClient(WebClient.Builder webClientBuilder, ObjectMapper objectMapper, String baseUrl, String secretKey) {
        this(webClientBuilder, objectMapper, baseUrl, secretKey, DEFAULT_MAX_CONNECTIONS);
    }

    @Autowired
    public TossPgClient(
            WebClient.Builder webClientBuilder,
            ObjectMapper objectMapper,
            @Value("${toss.base-url}") String baseUrl,
            @Value("${toss.secret-key}") String secretKey,
            @Value("${toss.max-connections:" + DEFAULT_MAX_CONNECTIONS + "}") int maxConnections) {
        // 시크릿 키 뒤에 ':'을 붙여 base64로 인코딩한 Basic 인증 (토스 API 인증 방식)
        String encoded = Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        // 토스 전용 연결 풀. 기본 WebClient는 앱 전체가 공유하는 풀(최대 500)을 써서, 토스 승인이 500건을 넘게 몰리면
        // 줄을 서야 했고(실험 5에서 게이트를 450으로 둔 이유) KOPIS 호출과도 자리를 다퉜음.
        // 승인 동시 수는 PgApprovalGate가 이 풀보다 작게 막고, 남는 연결은 환불·결제 조회가 씀
        this.connectionProvider = ConnectionProvider.builder("toss")
                .maxConnections(maxConnections)
                .build();
        this.webClient = webClientBuilder.clone()
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create(connectionProvider)))
                .baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + encoded)
                .build();
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    void closeConnections() {
        connectionProvider.dispose();
    }

    @Override
    public PgProvider provider() {
        return PgProvider.TOSS;
    }

    @Override
    public void approve(String paymentKey, String orderId, int amount) {
        try {
            post("/v1/payments/confirm",
                    Map.of("paymentKey", paymentKey, "orderId", orderId, "amount", amount),
                    // 토스 권장: 응답을 못 받아 다시 보낼 때 처음과 같은 멱등 키를 쓰면 토스가 처음 결과를 돌려줌(15일 유효).
                    // 지금은 결과 모름이면 다시 보내지 않고 결제 조회로 확정하지만, 같은 결제가 어떤 경로로든 두 번 나가도 승인이 한 번만 처리되게 함
                    "confirm-" + paymentKey, "결제 승인");
        } catch (BusinessException e) {
            // 연결 단계에서 실패(연결 거부·연결 타임아웃)하면 요청을 한 바이트도 보내지 않았으므로 승인됐을 리 없음.
            // 결과 모름(PROCESSING)으로 두지 않고 청구 없는 실패로 돌려서, 예약을 PENDING으로 되돌리고 바로 다시 결제하게 함
            if (e.getErrorCode() == ErrorCode.PG_UNAVAILABLE && isConnectFailure(e)) {
                throw new BusinessException(ErrorCode.PG_NOT_REACHED, ErrorCode.PG_NOT_REACHED.getMessage(), e);
            }
            throw e;
        }
        log.info("토스페이먼츠 결제 승인 완료. orderId={}", orderId);
    }

    // 원인 사슬에 ConnectException(Netty의 연결 거부·ConnectTimeoutException 포함)이 있으면 연결 전에 실패한 것
    private static boolean isConnectFailure(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void cancel(String paymentKey, String reason, Integer cancelAmount) {
        Map<String, Object> body = new HashMap<>();
        body.put("cancelReason", reason);
        if (cancelAmount != null) {
            body.put("cancelAmount", cancelAmount);
        }
        // 한 결제는 한 번만 취소하므로 paymentKey로 멱등 키를 만듦. 환불은 됐는데 DB 반영 전에 실패해 고객이 다시 취소해도
        // 토스가 처음 결과를 돌려줘서, 부분 환불이 두 번 나가지 않음 (전액 취소였을 땐 "이미 취소됨" 오류로 막혔던 자리)
        post("/v1/payments/{paymentKey}/cancel", body, "cancel-" + paymentKey, "결제 취소", paymentKey);
        log.info("토스페이먼츠 결제 취소(환불) 완료. reason={}, cancelAmount={}", reason, cancelAmount);
    }

    // 결제 조회 API. 승인 완료(DONE)만 승인으로 봄. 토스에 없는 결제는 승인되지 않은 것.
    // 다른 404(상점을 못 찾음 등)는 결제 상태를 알려 준 게 아니므로 미승인으로 단정하지 않음
    @Override
    public boolean isApproved(String paymentKey) {
        return findPayment(paymentKey)
                .map(payment -> "DONE".equals(payment.path("status").asText()))
                .orElse(false);
    }

    // 취소 내역(cancels)의 금액을 더해 실제로 환불된 금액을 구함 (수수료를 뗀 부분 환불은 PARTIAL_CANCELED)
    @Override
    public Optional<Integer> findRefundedAmount(String paymentKey) {
        JsonNode payment = findPayment(paymentKey)
                .orElseThrow(() -> new BusinessException(ErrorCode.PG_UNAVAILABLE, "환불할 결제를 토스에서 찾지 못했습니다."));
        int refunded = 0;
        for (JsonNode cancel : payment.path("cancels")) {
            refunded += cancel.path("cancelAmount").asInt();
        }
        return refunded > 0 ? Optional.of(refunded) : Optional.empty();
    }

    // 토스에 그 결제가 없으면 빈 값, 조회 자체가 실패하면 PG_UNAVAILABLE
    private Optional<JsonNode> findPayment(String paymentKey) {
        try {
            String body = webClient.get()
                    .uri("/v1/payments/{paymentKey}", paymentKey)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(TIMEOUT);
            return Optional.of(objectMapper.readTree(body));
        } catch (WebClientResponseException.NotFound e) {
            if (readTossField(e.getResponseBodyAsString(), "code").startsWith("NOT_FOUND_PAYMENT")) {
                return Optional.empty();
            }
            log.warn("토스페이먼츠 결제 조회 실패. body={}", e.getResponseBodyAsString());
            throw new BusinessException(ErrorCode.PG_UNAVAILABLE, "결제 조회 중 오류가 발생했습니다.", e);
        } catch (Exception e) {
            log.warn("토스페이먼츠 결제 조회 실패. 원인={}", e.getMessage());
            throw new BusinessException(ErrorCode.PG_UNAVAILABLE, "결제 조회 중 오류가 발생했습니다.", e);
        }
    }

    private void post(String uri, Map<String, Object> body, String idempotencyKey, String action, Object... uriVariables) {
        try {
            webClient.post()
                    .uri(uri, uriVariables)
                    .headers(headers -> {
                        if (idempotencyKey != null) {
                            headers.set("Idempotency-Key", idempotencyKey);
                        }
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .toBodilessEntity()
                    .block(TIMEOUT);
        } catch (WebClientResponseException e) {
            // 5xx는 거절이 아니라 처리됐는지 모르는 상태 -> 통신 오류와 같게 다룸
            if (e.getStatusCode().is5xxServerError()) {
                log.warn("토스페이먼츠 {} 서버 오류. status={}", action, e.getStatusCode());
                throw new BusinessException(ErrorCode.PG_UNAVAILABLE, action + " 통신 중 오류가 발생했습니다.", e);
            }
            // 같은 요청을 토스가 아직 처리 중이거나, 이미 승인·취소된 결제 -> 거절로 단정하지 않고, 조회해서 실제 결과를 확인하게 함
            // (승인 응답을 놓친 뒤 다시 승인을 보내면 ALREADY_PROCESSED_PAYMENT가 옴. 거절로 보면 돈은 나갔는데 예약은 PENDING으로 돌아감)
            if (RESULT_UNDECIDED_CODES.contains(readTossField(e.getResponseBodyAsString(), "code"))) {
                log.warn("토스페이먼츠 {} 결과 확인 필요. body={}", action, e.getResponseBodyAsString());
                throw new BusinessException(ErrorCode.PG_UNAVAILABLE, action + " 결과를 확인해야 합니다.", e);
            }
            // 토스는 실패 시 {"code": "...", "message": "..."}로 이유를 내려줌 -> 사용자에게 그 문구를 보여줌
            String message = readTossField(e.getResponseBodyAsString(), "message");
            log.warn("토스페이먼츠 {} 실패. status={}, body={}", action, e.getStatusCode(), e.getResponseBodyAsString());
            throw new BusinessException(ErrorCode.PAYMENT_REJECTED, action + "에 실패했습니다. " + message, e);
        } catch (RuntimeException e) {
            // 타임아웃·연결 실패: 처리됐는지 알 수 없음. 승인이면 PaymentService가 나중에 조회해서 결론을 냄
            log.warn("토스페이먼츠 {} 통신 오류. 원인={}", action, e.getMessage());
            throw new BusinessException(ErrorCode.PG_UNAVAILABLE, action + " 통신 중 오류가 발생했습니다.", e);
        }
    }

    private String readTossField(String responseBody, String field) {
        try {
            JsonNode value = objectMapper.readTree(responseBody).get(field);
            return value != null ? value.asText() : "";
        } catch (Exception e) {
            return "";
        }
    }
}
