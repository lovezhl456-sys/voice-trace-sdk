# Voice Trace SDK

为 Java 语音服务记录一次通话中发生了什么、在哪个环节等了多久。调用方只提交阶段、时间、代次和计数，后台线程批量发送 JSON。JDK 17 及以上，无第三方运行时依赖。

[下载版本](https://github.com/lovezhl456-sys/voice-trace-sdk/releases) · [查看源码](src/main/java/com/remond/voice/trace/VoiceTrace.java) · [本地回环测试](tests/VoiceTraceCheck.java) · [接入 MjSIP 语音中控](https://github.com/lovezhl456-sys/mjsip-media-gateway)

## 构建与验证

在仓库根目录使用 Bash 和完整 JDK，确保 `java`、`javac` 和 `jar` 可用。以下检查使用随机本机端口和合成数据，无需启动电话服务、连接云模型或安装采集器。

```bash
bash build.sh
bash tests/run.sh
```

将 SDK 安装到应用使用的 Maven 本地仓库。下面假设 SDK 和中控在同一个父目录下。

```bash
bash build.sh ../mjsip-media-gateway/.m2/repository
```

Maven 坐标为 `com.remond:voice-trace-sdk:0.1.2`。使用本地安装或从 Releases 取用。添加到应用的依赖列表。

```xml
<dependency>
  <groupId>com.remond</groupId>
  <artifactId>voice-trace-sdk</artifactId>
  <version>0.1.2</version>
</dependency>
```

## 最小示例

在服务启动时创建一个 `VoiceTrace`，每通电话调用 `call` 获取独立上下文。下面的单次示例把 SDK 生命周期缩短到一个进程。实际服务在退出时统一关闭，让发送线程有机会排空队列。

```java
import com.remond.voice.trace.VoiceTrace;

public class Example {
    public static void main(String[] args) {
        try (var trace = VoiceTrace.fromEnvironment("media-gateway")) {
            var call = trace.call("demo-0001", "demo");
            long start = System.nanoTime();
            call.mark("sip.answer", 0);
            call.elapsed("setup", 0, start, true);
        }
    }
}
```

未设置 `VOICE_TRACE_URL` 时默认关闭上报。若已部署兼容的采集端，可将 `VOICE_TRACE_URL` 设为对应的 HTTP 或 HTTPS 事件接口，例如 `http://127.0.0.1:9311/api/events`。仓库只提供客户端和自检用接收端。

| 选项 | 行为 |
|---|---|
| `VOICE_TRACE_TOKEN` | 可选，由运行环境注入，发送事件时使用 Bearer 请求头。不要在源码、示例或问题反馈中填写真实值 |
| `VOICE_TRACE_LINKS=1` | 对形如 `probe-` 后接 32 个小写十六进制字符的合成探针启用媒体分段关联。可选来源为 `cascade`、`model-audio`、`delegated` 和 `engineering` |
| `localHeaders` | 只为 localhost、127.0.0.1 和 IPv6 回环目标添加关联头。发送事件的目的地则由上面的采集端 URL 独立指定 |

## 接收事件

客户端以 HTTP POST 提交 JSON。请求正文由 `dropped` 和 `events` 组成。每条事件包含 `trace_id`、`route`、`component`、`phase`、`generation`、`start_us`、`duration_us`、`result` 和 `event_id`。开始时间和持续时间的单位均为微秒。关联事件可以带分段序号、字符数与 RTP 序号，降噪摘要可以带帧计数和处理耗时。

- 常规配置使用 8,192 条的有界队列，每批最多 128 条。队列饱和或上报失败时计入丢弃数量，后续批次携带这个计数，失败事件本身不重发。
- `trace_id` 最长 128 个字符，路由、组件与阶段标签最长 64 个字符，首字符用英文字母或数字，其余字符可包含 `.`、`_` 和 `-`。仅使用匿名标识。不要将号码、姓名、转写、媒体或密钥编码进这些字段。
- [测试](tests/run.sh)覆盖默认关闭、回环请求头、普通通话与合成探针隔离、采集端返回 503 后恢复、丢弃计数和关闭排空。

## 版本管理

这里按版本发布经验证的 SDK 源码。以 GitHub Releases 的版本标签为准。问题反馈请附 JDK、SDK 版本和最小合成复现。
