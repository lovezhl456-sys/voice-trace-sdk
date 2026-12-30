package com.remond.voice.trace;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** Reports numeric timings asynchronously. Audio threads never serialize or perform I/O. */
public final class VoiceTrace implements AutoCloseable {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    private static final boolean LINK_MEDIA = "1".equals(System.getenv("VOICE_TRACE_LINKS"));
    private static final int BATCH_SIZE = 128;
    private static final VoiceTrace DISABLED = new VoiceTrace();
    public static final String TRACE_HEADER = "X-Voice-Trace-Id";
    public static final String ROUTE_HEADER = "X-Voice-Trace-Route";
    public static final String SCOPE_HEADER = "X-Voice-Trace-Scope";
    public static final String SOURCE_HEADER = "X-Voice-Trace-Source";
    private static final Set<String> SOURCES = Set.of("cascade", "model-audio", "delegated", "engineering");
    public static final String GENERATION_HEADER = "X-Voice-Trace-Generation";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");
    public static final Call NOOP = new Call(DISABLED, "", "");
    private final URI endpoint;
    private final String source;
    private final String token;
    private final ArrayBlockingQueue<Event> queue;
    private final Thread sender;
    private final long originNs = System.nanoTime();
    private final long originUs = epochMicros(Instant.now());
    private final String processId = UUID.randomUUID().toString();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile boolean closed;

    private VoiceTrace() {
        endpoint = null;
        source = "";
        token = "";
        queue = null;
        sender = null;
    }

    public VoiceTrace(URI endpoint, String source, String token, int capacity) {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || !List.of("http", "https").contains(endpoint.getScheme()) || !LABEL.matcher(source).matches()
                || capacity < 1 || capacity > 65_536) {
            throw new IllegalArgumentException("Invalid voice trace configuration");
        }
        this.endpoint = endpoint;
        this.source = source;
        this.token = token == null ? "" : token;
        queue = new ArrayBlockingQueue<>(capacity);
        sender = new Thread(this::report, "voice-trace-reporter");
        sender.setDaemon(true);
        sender.start();
    }

    public static VoiceTrace fromEnvironment(String source) {
        String url = System.getenv("VOICE_TRACE_URL");
        if (url == null || url.isBlank()) {
            return DISABLED;
        }
        try {
            return new VoiceTrace(URI.create(url), source, System.getenv("VOICE_TRACE_TOKEN"), 8192);
        } catch (IllegalArgumentException invalid) {
            System.getLogger(VoiceTrace.class.getName()).log(System.Logger.Level.WARNING,
                    "Voice trace disabled: invalid collector configuration");
            return DISABLED;
        }
    }

    public Call call(String traceId, String route) {
        if (queue == null || traceId == null || !ID.matcher(traceId).matches()) {
            return NOOP;
        }
        return new Call(this, traceId, route != null && LABEL.matcher(route).matches() ? route : "default");
    }

    public long pendingDroppedEvents() {
        return dropped.get();
    }

    private static long epochMicros(Instant now) {
        return now.getEpochSecond() * 1_000_000 + now.getNano() / 1_000;
    }

    private String nextId() {
        return processId + "." + sequence.incrementAndGet();
    }

    private void add(String traceId, String route, String phase, long generation, long start, long end,
                     String result, Scope scope, int segment, int characters, int rtpSequence, DenoiseSummary denoise) {
        if (closed || !LABEL.matcher(phase).matches() || end - start < 0) {
            return;
        }
        Event event = new Event(traceId, route, phase, Math.max(0, generation),
                originUs + (start - originNs) / 1_000, (end - start) / 1_000, result,
                nextId(), scope, segment, characters, rtpSequence, denoise);
        if (!queue.offer(event)) {
            dropped.incrementAndGet();
        }
    }

    private void report() {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        var batch = new ArrayList<Event>(BATCH_SIZE);
        try {
            while (!closed || !queue.isEmpty()) {
                Event first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                long lost = dropped.getAndSet(0);
                var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(2))
                        .header("Content-Type", "application/json");
                if (!token.isEmpty()) {
                    request.header("Authorization", "Bearer " + token);
                }
                try {
                    int status = http.send(request.POST(HttpRequest.BodyPublishers.ofString(json(batch, lost))).build(),
                            HttpResponse.BodyHandlers.discarding()).statusCode();
                    if (status / 100 != 2) {
                        dropped.addAndGet(lost + batch.size());
                        Thread.sleep(250);
                    }
                } catch (IOException error) {
                    dropped.addAndGet(lost + batch.size());
                    Thread.sleep(250);
                } finally {
                    batch.clear();
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private String json(List<Event> batch, long lost) {
        StringBuilder json = new StringBuilder(128 * batch.size());
        json.append("{\"dropped\":").append(lost).append(",\"events\":[");
        for (int i = 0; i < batch.size(); i++) {
            Event e = batch.get(i);
            if (i != 0) {
                json.append(',');
            }
            json.append("{\"trace_id\":\"").append(e.id()).append("\",\"route\":\"").append(e.route())
                    .append("\",\"component\":\"").append(source).append("\",\"phase\":\"").append(e.phase())
                    .append("\",\"generation\":").append(e.generation()).append(",\"start_us\":").append(e.startUs())
                    .append(",\"duration_us\":").append(e.durationUs()).append(",\"result\":\"")
                    .append(e.result()).append("\",\"event_id\":\"").append(e.eventId()).append('"');
            if (e.scope() != null) {
                appendLabel(json, "scope_id", e.scope().id());
                appendLabel(json, "parent_scope_id", e.scope().parent());
                appendLabel(json, "source", e.scope().source());
            }
            appendNumber(json, "segment", e.segment());
            appendNumber(json, "characters", e.characters());
            appendNumber(json, "rtp_sequence", e.rtpSequence());
            if (e.denoise() != null) e.denoise().appendTo(json);
            json.append('}');
        }
        return json.append("]}").toString();
    }

    private static void appendLabel(StringBuilder json, String key, String value) {
        if (value != null) json.append(",\"").append(key).append("\":\"").append(value).append('"');
    }

    private static void appendNumber(StringBuilder json, String key, int value) {
        if (value >= 0) json.append(",\"").append(key).append("\":").append(value);
    }

    @Override
    public void close() {
        if (sender != null) {
            closed = true;
            try {
                sender.join(5_000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            if (sender.isAlive()) {
                System.getLogger(VoiceTrace.class.getName()).log(System.Logger.Level.WARNING,
                        "Trace shutdown timed out with an active reporter and {0} queued events", queue.size());
                sender.interrupt();
            }
        }
    }

    private record Event(String id, String route, String phase, long generation, long startUs, long durationUs,
                         String result, String eventId, Scope scope, int segment,
                         int characters, int rtpSequence, DenoiseSummary denoise) {}

    private record DenoiseSummary(boolean enabled, long processed, long raw, long fallback,
                                  long p95Us, String reason) {
        void appendTo(StringBuilder json) {
            json.append(",\"facts\":{\"enabled\":").append(enabled)
                    .append(",\"processed_frames\":").append(processed)
                    .append(",\"raw_frames\":").append(raw)
                    .append(",\"fallback_frames\":").append(fallback);
            if (processed > 0) json.append(",\"processing_p95_us\":").append(p95Us);
            if (reason != null) appendLabel(json, "fallback_reason", reason);
            json.append('}');
        }
    }

    public record Scope(String id, String parent, String source) {
        public Scope {
            if (id == null || !ID.matcher(id).matches() || (parent != null && !ID.matcher(parent).matches())
                    || id.equals(parent) || !SOURCES.contains(source)) {
                throw new IllegalArgumentException("Invalid voice trace scope");
            }
        }
    }

    public record Call(VoiceTrace sdk, String id, String route) {
        public boolean enabled() {
            return sdk.queue != null && !sdk.closed;
        }

        public void denoiseSummary(boolean enabled, long processed, long raw, long fallback, long p95Us,
                                   String reason) {
            if (!enabled()) return;
            if (reason != null && !Set.of("library", "init", "process", "invalid_frame").contains(reason)) {
                throw new IllegalArgumentException("Invalid denoise reason");
            }
            long now = System.nanoTime();
            sdk.add(id, route, "uplink.denoise_summary", 0, now, now, fallback == 0 ? "ok" : "error",
                    null, -1, -1, -1, new DenoiseSummary(enabled, processed, raw, fallback, p95Us, reason));
        }

        public Map<String, String> localHeaders(URI endpoint, Map<String, String> existing, long generation) {
            if (!enabled() || endpoint.getHost() == null || !LOOPBACK.contains(endpoint.getHost())) {
                return existing;
            }
            var headers = new HashMap<>(existing);
            headers.put(TRACE_HEADER, id);
            headers.put(ROUTE_HEADER, route);
            headers.put(GENERATION_HEADER, Long.toString(generation));
            return headers;
        }

        public Scope scope(String source, Scope parent) {
            return enabled() && LINK_MEDIA && id.matches("probe-[a-f0-9]{32}")
                    ? new Scope(sdk.nextId(), parent == null ? null : parent.id(), source) : null;
        }

        public Map<String, String> localHeaders(URI endpoint, Map<String, String> existing, long generation,
                                                Scope scope) {
            var headers = localHeaders(endpoint, existing, generation);
            if (headers != existing && scope != null) {
                headers.put(SCOPE_HEADER, scope.id());
                headers.put(SOURCE_HEADER, scope.source());
            }
            return headers;
        }

        public void mark(String phase, long generation, Scope scope, int segment, int characters) {
            if (scope == null) return;
            long now = System.nanoTime();
            linked(phase, generation, now, now, true, scope, segment, characters, -1);
        }

        public void linked(String phase, long generation, long start, long end, boolean success,
                           Scope scope, int segment, int characters, int rtpSequence) {
            if (enabled()) {
                sdk.add(id, route, phase, generation, start, end, success ? "ok" : "error",
                        scope, segment, characters, rtpSequence, null);
            }
        }

        public void mark(String phase, long generation) {
            long now = System.nanoTime();
            measure(phase, generation, now, now, true);
        }

        public void elapsed(String phase, long generation, long start, boolean success) {
            measure(phase, generation, start, System.nanoTime(), success);
        }

        public void measure(String phase, long generation, long start, long end, boolean success) {
            linked(phase, generation, start, end, success, null, -1, -1, -1);
        }
    }
}
