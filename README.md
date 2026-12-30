# Voice Trace SDK

**给 Java 语音服务加上通话时间线，定位用户说完到 AI 开口之间的等待。** 识别和判轮是否同时进行？第一段文字返回后，合成又用了多久？用户打断后，到达的音频还属于上一次回答吗？

Voice Trace SDK 把这些阶段记录成带通话标识、回答代次和时间戳的事件，后台批量发给你的采集端。需要 JDK 17 或更高版本，运行时只依赖 JDK。

[运行示例](#运行示例) · [链路追踪原理](#链路追踪原理) · [核心功能](#核心功能) · [接入方式](#接入方式) · [使用示例](#使用示例) · [事件格式](#事件格式) · [下载 JAR](https://github.com/lovezhl456-sys/voice-trace-sdk/releases/latest)

## 整体架构

![Java 业务线程通过 Call 记录事件，有界队列将事件交给后台线程。后台线程把 JSON 批量发往外部采集端。队满或发送失败时保留丢弃计数。](docs/architecture/event-flow.svg)

1. **应用选择测量点。** 在接听、转写、模型返回、语音合成或实际发帧的回调处埋点。SDK 不自动拦截模型或电话流量。
2. **SDK 负责计时和发送。** 每个服务进程可复用一个 `VoiceTrace`，每通电话创建一个 `Call`。业务线程只尝试入队，JSON 序列化和 HTTP 请求由后台线程完成。
3. **采集端还原时间线。** 按通话和回答代次归组，再按事件开始时间排序。生产采集、存储和可视化由接入方提供。本仓库包含 Java 客户端、回环自检和可运行示例。

## 运行示例

只需 Git、Bash 和完整 JDK 17+。在空目录执行以下命令。示例在 `127.0.0.1` 随机端口启动临时接收端，退出时自动关闭。无需电话服务、模型密钥或外部采集器。

```bash
git clone https://github.com/lovezhl456-sys/voice-trace-sdk.git
cd voice-trace-sdk
bash tests/run.sh
java --add-modules jdk.httpserver -cp target/voice-trace-sdk-0.1.2.jar docs/examples/TraceDemo.java
```

看到 `Voice Trace SDK checks passed` 表示自检通过。[TraceDemo.java](docs/examples/TraceDemo.java) 随后会打印一个或多个 JSON 批次。将各批的 `events` 合在一起，你会看到同一通 `demo-001` 的 8 条事件，包含 2 个时刻和 6 个区间。

## 链路追踪原理

**先找同一通话里的同一次回答，再看各个阶段如何重叠。** 下图使用示例中的合成时间，仅用于演示读法。

![合成时间线。短段识别、声学判轮和主识别并行，最长 180 毫秒；接着首段文字 80 毫秒、首段合成 80 毫秒、RTP 排队 20 毫秒，首帧在第 360 毫秒发出。](docs/architecture/call-timing.svg)

| 要回答的问题 | 用到的字段 | 读法 |
| --- | --- | --- |
| 哪一通电话？ | `trace_id`、`route` | 所有参与组件复用同一匿名通话 ID。`route` 区分业务路径。 |
| 哪一次回答？ | `generation` | 由应用维护。打断后切换代次，旧请求的迟到回调仍携带旧值。 |
| 哪个环节？ | `component`、`phase` | 前者标识上报组件，后者标识阶段，例如 `asr.final` 或 `tts.first_pcm`。阶段名由应用定义。 |
| 何时发生、持续多久？ | `start_us`、`duration_us` | 都以微秒表示。区间终点等于两者之和。按事件时间对齐，网络到达顺序可能不同。 |

示例中三路分析在同一时刻开始，分别耗时 40、120、180 ms。把所有阶段相加会得到 520 ms，重复计算了并行时间。用两个边界事件的 `start_us` 相减即可得到本轮等待时间。

```text
(首帧发出 rtp.first_sent − 用户末声 caller.last_voice) ÷ 1,000
= 180 + 80 + 80 + 20
= 360 ms
```

这里测到的是**网关首帧发出**。要知道对端何时听见正文，还需要接收端的播放证据。SDK 使用 `System.nanoTime()` 计算进程内耗时，并以实例启动时的系统时间为基准换算开始时间。跨主机比较时要另行核对时钟偏差。

## 核心功能

| 场景 | API | 用法 |
| --- | --- | --- |
| 标记时刻 | `call.mark` | 接听、开始打断、结束通话。事件时长为零。 |
| 测量一段操作 | `call.elapsed` | 提供起始纳秒值，调用时自动取结束时间。 |
| 记录异步区间 | `call.measure` | 提供同一时钟上的起止纳秒值和成功标记，可在回调中补记。 |
| 跨本机组件关联 | `call.localHeaders` | 为回环请求返回带通话 ID、路由、回答代次的请求头。 |
| 关联媒体分段 | `call.scope`、`call.linked` | 合成探针可关联父子范围、分段序号、字符数和 RTP 序号。 |
| 汇总降噪处理 | `call.denoiseSummary` | 记录处理帧、原始帧、回退帧、处理耗时 P95 和可选回退原因。 |
| 检查上报状态 | `call.enabled()`、`trace.pendingDroppedEvents()` | 查看该通是否启用和实例当前待报告的丢弃数。它们都不能证明采集端已经写入数据。 |

## 接入方式

### 直接使用 JAR

从 [v0.1.2 Release](https://github.com/lovezhl456-sys/voice-trace-sdk/releases/tag/v0.1.2) 下载 JAR、POM 和 `SHA256SUMS`。放在同一目录，运行 `shasum -a 256 -c SHA256SUMS` 校验后，把 JAR 加入应用的编译和运行类路径。也可以在源码根目录执行 `bash build.sh`，制品位于 `target/voice-trace-sdk-0.1.2.jar`。

### 使用 Maven

在 SDK 源码根目录执行下列命令，将 JAR 和 POM 安装到本地仓库。若应用使用独立的 Maven 仓库，请把路径换成该目录。

```bash
bash build.sh "$HOME/.m2/repository"
```

在应用的 `pom.xml` 依赖列表中加入以下坐标。

```xml
<dependency>
  <groupId>com.remond</groupId>
  <artifactId>voice-trace-sdk</artifactId>
  <version>0.1.2</version>
</dependency>
```

当 SDK 和 [MjSIP 语音中控](https://github.com/lovezhl456-sys/mjsip-media-gateway) 在同一父目录时，可在 SDK 目录执行 `bash build.sh ../mjsip-media-gateway/.m2/repository`。

### 配置事件上报

使用 `VoiceTrace.fromEnvironment("media-gateway")` 时，在启动应用前设置环境变量。下面的地址仅作示例，请换成自己的接收接口。

```bash
export VOICE_TRACE_URL="http://127.0.0.1:9311/api/events"
```

| 变量 | 行为 |
| --- | --- |
| `VOICE_TRACE_URL` | HTTP 或 HTTPS 接口。未设置或为空时关闭上报。无效地址会触发警告并停用上报。 |
| `VOICE_TRACE_TOKEN` | 可选。非空时发送 Bearer 认证头。通过运行环境注入，勿写入源码或日志。 |
| `VOICE_TRACE_LINKS` | 可选。设为 `1` 后，符合格式的合成探针可创建媒体关联范围。 |

也可用 `new VoiceTrace(endpoint, component, token, capacity)` 显式配置。队列容量范围为 1 至 65,536。上面的演示程序使用这个构造器，固定指向临时回环端口。

## 使用示例

### 给接听和语音合成加计时

在服务启动时创建一次 `GatewayTiming`，接听时传入本通的匿名 ID。每次调用合成服务时，把当前回答代次和实际操作传给 `synthesize`。用 `finally` 同时覆盖成功和抛出异常的路径。

```java
import com.remond.voice.trace.VoiceTrace;
import java.util.concurrent.Callable;

public final class GatewayTiming implements AutoCloseable {
    private final VoiceTrace trace = VoiceTrace.fromEnvironment("media-gateway");

    public VoiceTrace.Call onAnswer(String traceId) {
        var call = trace.call(traceId, "sip");
        call.mark("sip.answer", 0);
        return call;
    }

    public <T> T synthesize(VoiceTrace.Call call, long generation,
                            Callable<T> synthesizeOnce) throws Exception {
        long start = System.nanoTime();
        boolean ok = false;
        try {
            T audio = synthesizeOnce.call();
            ok = true;
            return audio;
        } finally {
            call.elapsed("tts.synthesize", generation, start, ok);
        }
    }

    @Override
    public void close() {
        trace.close();
    }
}
```

这里测量的是同步调用耗时。如果合成接口只返回一个异步任务，想测首段音频等待时间，就在请求发出时保存 `System.nanoTime()` 和当前代次，在首段音频回调里用 `measure` 结束计时。应用退出时再关闭共享实例。

在真实项目中，可对照语音中控的 [SessionManager](https://github.com/lovezhl456-sys/mjsip-media-gateway/blob/master/src/main/java/com/remond/speechgateway/service/SessionManager.java) 查看通话生命周期，或查看 [GatewaySession](https://github.com/lovezhl456-sys/mjsip-media-gateway/blob/master/src/main/java/com/remond/speechgateway/service/GatewaySession.java) 如何记录媒体处理与下行排队。

### 把通话标识传给本机服务

以下代码放在已有 `VoiceTrace.Call call` 和当前 `generation` 的请求构造处。接收方需读取这些头，并在自己的埋点中沿用同一通话 ID 和代次。

```java
var endpoint = java.net.URI.create("http://127.0.0.1:19372/");
var headers = call.localHeaders(endpoint, java.util.Map.of(), generation);
var request = java.net.http.HttpRequest.newBuilder(endpoint);
headers.forEach(request::header);
```

启用时，`localHeaders` 仅向 `localhost`、`127.0.0.1` 和 `[::1]` 添加 `X-Voice-Trace-Id`、`X-Voice-Trace-Route` 与 `X-Voice-Trace-Generation`。其他目标沿用原请求头。请为每个目标分别构造请求头。事件上报地址由 `VOICE_TRACE_URL` 或构造器独立设置。

<details>
<summary>进阶示例 · 关联一次合成探针的父子阶段和 RTP 分段</summary>

启动进程前设置 `VOICE_TRACE_LINKS=1`。在已有的 `VoiceTrace trace` 上创建合成探针。`scope` 要求 ID 为 `probe-` 加 32 个小写十六进制字符。普通通话和未启用关联的进程会得到 `null`。

```java
var probe = trace.call("probe-0123456789abcdef0123456789abcdef", "test");
var parent = probe.scope("engineering", null);
var child = probe.scope("cascade", parent);
if (child != null) {
    probe.mark("tts.segment_ready", 1, child, 0, 12);
    long sent = System.nanoTime();
    probe.linked("rtp.sent", 1, sent, sent, true, child, 0, 12, 3201);
}
```

例中的分段序号为 0，字符数为 12，RTP 序号为 3201。它们是合成示例值。可用来源包括 `cascade`、`model-audio`、`delegated` 和 `engineering`。事件可附带 `scope_id`、`parent_scope_id`、`source`、`segment`、`characters`、`rtp_sequence`。带 `Scope` 的回环头重载还可传递关联范围和来源。

</details>

## 事件格式

采集端接收 `Content-Type: application/json` 的 HTTP POST。每个请求含 `dropped` 和 `events`，返回任意 2xx 状态表示该批被接受。下例只展示一条事件，时间戳和事件 ID 用于说明字段格式。

```json
{
  "dropped": 0,
  "events": [
    {
      "trace_id": "demo-001",
      "route": "local",
      "component": "demo-gateway",
      "phase": "asr.final",
      "generation": 1,
      "start_us": 1700000000000000,
      "duration_us": 180000,
      "result": "ok",
      "event_id": "00000000-0000-4000-8000-000000000001.4"
    }
  ]
}
```

- `duration_us = 180000` 表示该环节持续 180 ms。`result` 为 `ok` 或 `error`。`event_id` 标识单条事件，`trace_id` 串联整通电话。
- `trace_id` 最长 128 个字符。组件、路由、阶段名最长 64 个字符。首字符须为英文字母或数字，其余还可使用 `.`、`_`、`-`。无效通话 ID 返回停用的 `Call`，无效路由回退为 `default`。
- 使用匿名标识和固定阶段名。不要把电话号码、姓名、转写、音频或密钥放进标识和标签。降噪摘要的 `facts` 只包含统计信息。

## 上报失败时会发生什么

| 条件 | SDK 的处理 |
| --- | --- |
| 队列已满 | 当前事件丢弃，计数加一。业务线程不等待空位。 |
| HTTP 非 2xx 或 I/O 失败 | 将本批事件数和原先待报告的丢弃数记回计数器，暂停 250 ms。失败事件不重发。 |
| 采集端恢复 | 有新事件时，下一批携带待报告的 `dropped` 数量。它是实例级计数，不能直接归因到某一通电话。 |
| 应用退出 | `close()` 最多等待 5 秒让后台线程排空。超时会中断发送，尚未发出的事件可能丢失。 |

环境变量方式默认最多缓存 8,192 条，每批最多 128 条。连接超时 1 秒，单次请求超时 2 秒。队列只在内存中保留。若长时间收不到事件，先检查 `call.enabled()`、采集地址、接收端的 HTTP 状态和 `pendingDroppedEvents()`。

[SDK 源码](src/main/java/com/remond/voice/trace/VoiceTrace.java) · [503 后恢复和关闭自检](tests/VoiceTraceCheck.java) · [版本记录](https://github.com/lovezhl456-sys/voice-trace-sdk/releases)

本仓库按版本发布。反馈问题时请附 JDK 版本、SDK 版本和最小合成示例。
