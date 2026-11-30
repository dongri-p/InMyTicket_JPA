// 실험 5용 가짜 토스페이먼츠 서버: 승인 응답을 일부러 늦게 돌려줘서 "PG가 느릴 때" 우리 서버가 어떻게 되는지 본다.
// 실행: java perf/mock-pg/MockPg.java <port> <지연 ms>   (앱은 --toss.base-url=http://localhost:<port>)
//  - POST /v1/payments/confirm          : 지연 뒤 200, paymentKey를 승인됨으로 기록
//  - GET  /v1/payments/{paymentKey}     : 승인된 키면 DONE, 아니면 404 NOT_FOUND_PAYMENT (복구 스케줄러용)
//  - POST /v1/payments/{paymentKey}/cancel : 200
//  - GET  /stats                        : 받은 승인 요청 수, 동시에 처리 중이던 최대 요청 수
// 요청마다 가상 스레드라 동시 요청 수에 제한이 없음 -> 막힘이 생기면 우리 서버 쪽 문제
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MockPg {
    static final AtomicInteger confirms = new AtomicInteger();
    static final AtomicInteger inFlight = new AtomicInteger();
    static final AtomicInteger maxInFlight = new AtomicInteger();
    static final Set<String> approved = ConcurrentHashMap.newKeySet();
    static final Pattern KEY = Pattern.compile("\"paymentKey\"\s*:\s*\"([^\"]+)\"");

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(args[0]);
        long latencyMs = Long.parseLong(args[1]);
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 4096);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> {
            try { handle(ex, latencyMs); } catch (Exception e) { send(ex, 500, "{}"); }
        });
        server.start();
        System.out.println("mock pg on " + port + " latency " + latencyMs + "ms");
    }

    static void handle(HttpExchange ex, long latencyMs) throws Exception {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if (path.equals("/stats")) {
            send(ex, 200, "{\"confirms\":" + confirms.get() + ",\"maxInFlight\":" + maxInFlight.get() + "}");
            return;
        }
        if (path.equals("/reset")) {
            confirms.set(0); maxInFlight.set(0); approved.clear();
            send(ex, 200, "{}");
            return;
        }
        if (method.equals("POST") && path.equals("/v1/payments/confirm")) {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            confirms.incrementAndGet();
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(latencyMs);
            } finally {
                inFlight.decrementAndGet();
            }
            Matcher m = KEY.matcher(body);
            if (m.find()) approved.add(m.group(1));
            send(ex, 200, "{\"status\":\"DONE\"}");
            return;
        }
        if (method.equals("POST") && path.endsWith("/cancel")) {
            send(ex, 200, "{\"status\":\"CANCELED\"}");
            return;
        }
        if (method.equals("GET") && path.startsWith("/v1/payments/")) {
            String key = path.substring("/v1/payments/".length());
            if (approved.contains(key)) send(ex, 200, "{\"status\":\"DONE\"}");
            else send(ex, 404, "{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"없음\"}");
            return;
        }
        send(ex, 404, "{}");
    }

    static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
