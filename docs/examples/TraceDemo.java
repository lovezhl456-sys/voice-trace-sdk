import com.remond.voice.trace.VoiceTrace;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 合成一轮通话的 8 条事件。只在本机随机端口接收，不读取环境中的采集地址或令牌。 */
public final class TraceDemo {
    public static void main(String[] args) throws Exception {
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var batches = new AtomicInteger();
        receiver.createContext("/api/events", exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                System.out.println(new String(body, StandardCharsets.UTF_8));
                batches.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        receiver.start();
        try {
            var url = URI.create("http://127.0.0.1:" + receiver.getAddress().getPort() + "/api/events");
            try (var trace = new VoiceTrace(url, "demo-gateway", null, 64)) {
                var call = trace.call("demo-001", "local");
                // 用过去的一段合成时间轴演示并行，避免把机器速度误当成模型性能。
                long origin = System.nanoTime() - TimeUnit.SECONDS.toNanos(1);
                recordPhase(call, origin, "caller.last_voice", 0, 0);
                recordPhase(call, origin, "asr.short", 0, 40);
                recordPhase(call, origin, "atd.final", 0, 120);
                recordPhase(call, origin, "asr.final", 0, 180);
                recordPhase(call, origin, "llm.first_chunk", 180, 260);
                recordPhase(call, origin, "tts.first_pcm", 260, 340);
                recordPhase(call, origin, "rtp.queue", 340, 360);
                recordPhase(call, origin, "rtp.first_sent", 360, 360);
            }
            if (batches.get() == 0) throw new IllegalStateException("未收到回环事件");
        } finally {
            receiver.stop(0);
        }
    }

    private static void recordPhase(VoiceTrace.Call call, long origin, String phase,
                                    long fromMs, long toMs) {
        call.measure(phase, 1, origin + TimeUnit.MILLISECONDS.toNanos(fromMs),
                origin + TimeUnit.MILLISECONDS.toNanos(toMs), true);
    }
}
