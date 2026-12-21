package com.example.dongri.inmyticket;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;

import com.example.dongri.inmyticket.external.TossPgClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

// 토스페이먼츠 API를 로컬 HTTP 서버로 흉내 내서, 요청 형식(경로·인증 헤더·본문)과 실패 응답 처리를 확인
public class TossPgClientTest {

    private static final String SECRET_KEY = "test_sk_dummy";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;
    private final AtomicReference<String> requestPath = new AtomicReference<>();
    private final AtomicReference<String> requestAuthorization = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private final AtomicReference<String> requestIdempotencyKey = new AtomicReference<>();

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("승인 요청은 시크릿 키 Basic 인증으로 confirm API에 paymentKey·orderId·amount를 보낸다")
    void approve_sendsConfirmRequest() throws IOException {
        TossPgClient client = clientRespondingWith(200, "{\"status\":\"DONE\"}");

        client.approve("pay_key_1", "imt-7-abc123", 150000);

        Assertions.assertEquals("/v1/payments/confirm", requestPath.get());
        String expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString((SECRET_KEY + ":").getBytes(StandardCharsets.UTF_8));
        Assertions.assertEquals(expectedAuth, requestAuthorization.get());
        JsonNode body = objectMapper.readTree(requestBody.get());
        Assertions.assertEquals("pay_key_1", body.get("paymentKey").asText());
        Assertions.assertEquals("imt-7-abc123", body.get("orderId").asText());
        Assertions.assertEquals(150000, body.get("amount").asInt());
    }

    @Test
    @DisplayName("승인 요청은 결제마다 같은 멱등 키로 보낸다 (응답을 못 받아 다시 보내도 토스가 처음 결과를 돌려줌)")
    void approve_sendsIdempotencyKeyPerPayment() throws IOException {
        TossPgClient client = clientRespondingWith(200, "{\"status\":\"DONE\"}");

        client.approve("pay_key_1", "imt-7-abc123", 150000);
        Assertions.assertEquals("confirm-pay_key_1", requestIdempotencyKey.get());

        requestIdempotencyKey.set(null);
        client.approve("pay_key_1", "imt-7-abc123", 150000);
        Assertions.assertEquals("confirm-pay_key_1", requestIdempotencyKey.get());
    }

    @Test
    @DisplayName("토스가 실패 응답을 주면 토스의 실패 문구를 담아 예외를 던진다")
    void approve_errorResponse_throwsWithTossMessage() throws IOException {
        TossPgClient client = clientRespondingWith(400,
                "{\"code\":\"REJECT_CARD_PAYMENT\",\"message\":\"한도초과 혹은 잔액부족으로 결제에 실패했습니다.\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class,
                () -> client.approve("pay_key_1", "imt-7-abc123", 150000));

        Assertions.assertTrue(thrown.getMessage().contains("한도초과 혹은 잔액부족"), thrown.getMessage());
    }

    @Test
    @DisplayName("토스 서버 오류(5xx)는 거절이 아니라 결과를 모르는 통신 오류로 본다")
    void approve_serverError_isUnavailableNotRejected() throws IOException {
        TossPgClient client = clientRespondingWith(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"내부 오류\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class,
                () -> client.approve("pay_key_1", "imt-7-abc123", 150000));

        Assertions.assertEquals(ErrorCode.PG_UNAVAILABLE, thrown.getErrorCode());
    }

    @Test
    @DisplayName("결제 조회: 승인 완료(DONE)만 승인으로 보고 조회 경로는 paymentKey다")
    void isApproved_onlyDoneIsApproved() throws IOException {
        TossPgClient done = clientRespondingWith(200, "{\"status\":\"DONE\"}");
        Assertions.assertTrue(done.isApproved("pay_key_1"));
        Assertions.assertEquals("/v1/payments/pay_key_1", requestPath.get());
        server.stop(0);

        TossPgClient inProgress = clientRespondingWith(200, "{\"status\":\"IN_PROGRESS\"}");
        Assertions.assertFalse(inProgress.isApproved("pay_key_1"));
    }

    @Test
    @DisplayName("결제 조회: 토스에 없는 결제(404)는 승인되지 않은 것이다")
    void isApproved_notFound_isFalse() throws IOException {
        TossPgClient client = clientRespondingWith(404, "{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"존재하지 않는 결제 정보 입니다.\"}");

        Assertions.assertFalse(client.isApproved("pay_key_1"));
    }

    @Test
    @DisplayName("결제 조회: 결제가 없다는 뜻이 아닌 404는 미승인으로 단정하지 않는다")
    void isApproved_otherNotFound_throws() throws IOException {
        TossPgClient client = clientRespondingWith(404, "{\"code\":\"NOT_FOUND_MERCHANT\",\"message\":\"존재하지 않는 상점 정보입니다.\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class, () -> client.isApproved("pay_key_1"));

        Assertions.assertEquals(ErrorCode.PG_UNAVAILABLE, thrown.getErrorCode());
    }

    @Test
    @DisplayName("결제 조회: 서버 오류면 미승인으로 단정하지 않고 예외를 던진다")
    void isApproved_serverError_throws() throws IOException {
        TossPgClient client = clientRespondingWith(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"내부 오류\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class, () -> client.isApproved("pay_key_1"));

        Assertions.assertEquals(ErrorCode.PG_UNAVAILABLE, thrown.getErrorCode());
    }

    @Test
    @DisplayName("취소 요청은 paymentKey 경로로 취소 사유·환불 금액과 함께, 결제마다 같은 멱등 키로 보낸다")
    void cancel_sendsCancelRequest() throws IOException {
        TossPgClient client = clientRespondingWith(200, "{\"status\":\"PARTIAL_CANCELED\"}");

        client.cancel("pay_key_1", "고객 예매 취소", 135000);

        Assertions.assertEquals("/v1/payments/pay_key_1/cancel", requestPath.get());
        Assertions.assertEquals("고객 예매 취소",
                objectMapper.readTree(requestBody.get()).get("cancelReason").asText());
        Assertions.assertEquals(135000, objectMapper.readTree(requestBody.get()).get("cancelAmount").asInt());
        Assertions.assertEquals("cancel-pay_key_1", requestIdempotencyKey.get());
    }

    @Test
    @DisplayName("환불 금액을 안 주면(보상 취소) 전액 취소로 보낸다")
    void cancel_withoutAmount_cancelsAll() throws IOException {
        TossPgClient client = clientRespondingWith(200, "{\"status\":\"CANCELED\"}");

        client.cancel("pay_key_1", "결제 반영 실패로 승인 취소", null);

        Assertions.assertNull(objectMapper.readTree(requestBody.get()).get("cancelAmount"));
    }

    @Test
    @DisplayName("환불 조회: 취소 내역의 금액을 더해 돌려주고, 취소된 적이 없으면 빈 값이다")
    void findRefundedAmount_sumsCancels() throws IOException {
        TossPgClient refunded = clientRespondingWith(200,
                "{\"status\":\"PARTIAL_CANCELED\",\"cancels\":[{\"cancelAmount\":135000}]}");
        Assertions.assertEquals(Optional.of(135000), refunded.findRefundedAmount("pay_key_1"));
        server.stop(0);

        TossPgClient notRefunded = clientRespondingWith(200, "{\"status\":\"DONE\",\"cancels\":null}");
        Assertions.assertEquals(Optional.empty(), notRefunded.findRefundedAmount("pay_key_1"));
    }

    @Test
    @DisplayName("환불 조회: 토스가 오류를 주면 환불 안 됨으로 단정하지 않는다")
    void findRefundedAmount_serverError_throws() throws IOException {
        TossPgClient client = clientRespondingWith(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"내부 오류\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class, () -> client.findRefundedAmount("pay_key_1"));

        Assertions.assertEquals(ErrorCode.PG_UNAVAILABLE, thrown.getErrorCode());
    }

    @Test
    @DisplayName("이미 취소된 결제라는 응답은 거절로 보지 않고 결과 확인이 필요한 상태로 다룬다")
    void cancel_alreadyCanceled_isUndecided() throws IOException {
        TossPgClient client = clientRespondingWith(400, "{\"code\":\"ALREADY_CANCELED_PAYMENT\",\"message\":\"이미 취소된 결제 입니다.\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class,
                () -> client.cancel("pay_key_1", "고객 예매 취소", 135000));

        Assertions.assertEquals(ErrorCode.PG_UNAVAILABLE, thrown.getErrorCode());
    }

    @Test
    @DisplayName("이미 처리된 결제라는 승인 응답은 거절로 보지 않고 결과 확인이 필요한 상태로 다룬다")
    void approve_alreadyProcessed_isUndecided() throws IOException {
        TossPgClient client = clientRespondingWith(400, "{\"code\":\"ALREADY_PROCESSED_PAYMENT\",\"message\":\"이미 처리된 결제 입니다.\"}");

        BusinessException thrown = Assertions.assertThrows(BusinessException.class,
                () -> client.approve("pay_key_1", "order-1", 135000));

        Assertions.assertEquals(ErrorCode.PG_UNAVAILABLE, thrown.getErrorCode());
    }

    @Test
    @DisplayName("토스 승인은 공용 연결 풀(최대 500)에 묶이지 않고 600건을 동시에 보낸다")
    void approve_usesOwnConnectionPool_beyondSharedDefault() throws Exception {
        int requests = 600;
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 2048);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                exchange.getRequestBody().readAllBytes();
                Thread.sleep(3000);   // 느린 PG: 응답 전에 다음 요청들이 쌓이게 함
                byte[] body = "{\"status\":\"DONE\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
        });
        server.start();
        TossPgClient client = new TossPgClient(WebClient.builder(), objectMapper,
                "http://127.0.0.1:" + server.getAddress().getPort(), SECRET_KEY);

        AtomicInteger failures = new AtomicInteger();
        AtomicReference<String> firstFailure = new AtomicReference<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requests; i++) {
                int n = i;
                callers.submit(() -> {
                    try {
                        client.approve("pay_key_" + n, "imt-" + n, 1000);
                    } catch (RuntimeException e) {
                        failures.incrementAndGet();
                        firstFailure.compareAndSet(null, String.valueOf(e.getCause()));
                    }
                });
            }
        }

        // 공용 풀을 쓰던 수정 전에는 정확히 500에서 멈췄음 (나머지는 풀 대기 줄에서 기다림)
        Assertions.assertTrue(maxInFlight.get() > 500, "PG에 동시에 도착한 승인 요청 수: " + maxInFlight.get());
        Assertions.assertEquals(0, failures.get(), firstFailure.get());
    }

    private TossPgClient clientRespondingWith(int status, String json) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            requestAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        return new TossPgClient(WebClient.builder(), objectMapper, baseUrl, SECRET_KEY);
    }
}
