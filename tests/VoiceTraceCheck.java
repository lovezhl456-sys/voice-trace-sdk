import com.remond.voice.trace.VoiceTrace;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 只使用随机本机端口和合成事件，不读取开发机的既有连接配置。 */
public final class VoiceTraceCheck {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        check(!VoiceTrace.fromEnvironment("sample").call("demo", "test").enabled(), "默认应关闭");
        var seen = new LinkedBlockingQueue<String>();
        var reject = new AtomicBoolean(true);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/events", exchange -> {
            try (exchange) {
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean valid = exchange.getRequestMethod().equals("POST")
                        && "application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"));
                if (valid) seen.add(body);
                exchange.sendResponseHeaders(!valid ? 400 : reject.getAndSet(false) ? 503 : 204, -1);
            }
        });
        server.start();
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/events");
        try {
            var sdk = new VoiceTrace(endpoint, "sample", null, 32);
            var call = sdk.call("probe-0123456789abcdef0123456789abcdef", "demo");
            try (sdk) {
                check(call.enabled(), "有效标识应启用");
                check(!sdk.call("not a valid id", "demo").enabled(), "无效标识应关闭该通");
                var headers = Map.of("Accept", "application/json");
                var scope = call.scope("engineering", null);
                check(scope != null, "合成探针应能关联");
                check(sdk.call("ordinary", "demo").scope("engineering", null) == null, "普通通话不关联");
                var local = call.localHeaders(endpoint, headers, 3, scope);
                check("3".equals(local.get(VoiceTrace.GENERATION_HEADER)), "本地代次");
                check(scope.id().equals(local.get(VoiceTrace.SCOPE_HEADER)), "本地关联");
                check(call.localHeaders(URI.create("https://example.org"), headers, 3, scope) == headers,
                        "外部地址保持原请求头");
                check(headers.size() == 1, "不能修改原请求头");
                call.mark("first", 1);
                var first = seen.poll(5, TimeUnit.SECONDS);
                check(first != null && first.contains("\"phase\":\"first\""), "首批事件未收到");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (sdk.pendingDroppedEvents() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
                check(sdk.pendingDroppedEvents() == 1, "失败批次应计入丢弃数量");
                call.mark("recovered", 2);
                var recovered = seen.poll(5, TimeUnit.SECONDS);
                check(recovered != null && recovered.contains("\"dropped\":1")
                        && recovered.contains("\"phase\":\"recovered\"")
                        && !recovered.contains("\"phase\":\"first\""), "仅发送新事件及丢弃计数");
                call.denoiseSummary(true, 8, 1, 0, 55, null);
            }
            var summary = seen.poll(3, TimeUnit.SECONDS);
            check(summary != null && summary.contains("\"processing_p95_us\":55"), "关闭前排空队列");
            check(!call.enabled(), "关闭后停用");
            System.out.println("Voice Trace SDK checks passed");
        } finally {
            server.stop(0);
        }
    }
}
