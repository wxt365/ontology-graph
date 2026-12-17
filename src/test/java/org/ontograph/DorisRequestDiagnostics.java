package org.ontograph;

import java.io.IOException;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.ontograph.observability.QueryMetrics;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

/** 真实Doris验收的可选慢请求现场采集；不更改HTTP期限、不重发请求、不读取业务SQL或凭据。 */
public final class DorisRequestDiagnostics {
    private static final Semaphore DUMPS = new Semaphore(1);
    /** 原HTTP期限15秒，在5秒时取一次现场，便于失败后仍能看到存活中的执行线程。 */
    private static final long SAMPLE_AFTER_MS = 5000;

    private DorisRequestDiagnostics() { }

    public static HttpResponse<String> send(ServletWebServerApplicationContext server, HttpClient client,
            HttpRequest request) throws IOException, InterruptedException {
        if (!Boolean.getBoolean("ontograph.test.diagnostics"))
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        long started = System.nanoTime(), wallStarted = System.currentTimeMillis();
        String requestId = UUID.randomUUID().toString();
        return observe(client, request, SAMPLE_AFTER_MS,
                reason -> capture(server, requestId, reason, started, wallStarted));
    }

    /** 测试可控采样时机，验证现场采集不会重发请求或覆盖原异常。 */
    static HttpResponse<String> observe(HttpClient client, HttpRequest request, long sampleAfterMs,
            java.util.function.Consumer<String> diagnostic) throws IOException, InterruptedException {
        var watcher = Thread.ofVirtual().name("ontograph-test-http-watch").start(() -> {
            try {
                Thread.sleep(sampleAfterMs);
                diagnose(diagnostic, "slow");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 500) diagnose(diagnostic, "http_5xx");
            return response;
        } catch (IOException error) {
            diagnose(diagnostic, error.getClass().getSimpleName());
            throw error;
        } finally {
            watcher.interrupt();
        }
    }

    private static void diagnose(java.util.function.Consumer<String> diagnostic, String reason) {
        try { diagnostic.accept(reason); }
        catch (RuntimeException failure) {
            System.err.println("Doris验收现场采集失败 type=" + failure.getClass().getSimpleName());
        }
    }

    private static void capture(ServletWebServerApplicationContext server, String requestId, String reason,
            long started, long wallStarted) {
        if (!DUMPS.tryAcquire()) return;
        Process process = null;
        try {
            var directory = Files.createTempDirectory("ontograph-http-diagnostic-");
            var sample = new LinkedHashMap<String, Object>();
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            long wallElapsed = System.currentTimeMillis() - wallStarted;
            sample.put("requestId", requestId);
            sample.put("reason", reason);
            sample.put("elapsedMs", elapsed);
            sample.put("wallElapsedMs", wallElapsed);
            sample.put("clockGapMs", wallElapsed - elapsed);
            // Hikari统计有缓存周期，保留原样，不将单次非零观测认定为泄漏。
            var pool = server.getBean(HikariDataSource.class).getHikariPoolMXBean();
            sample.put("poolActive", pool.getActiveConnections());
            sample.put("poolIdle", pool.getIdleConnections());
            sample.put("poolPending", pool.getThreadsAwaitingConnection());
            var gauges = new ArrayList<Map<String, Object>>();
            for (var gauge : server.getBean(MeterRegistry.class).find("ontograph.metadata.stage.active").gauges()) {
                if (gauge.value() != 0)
                    gauges.add(Map.of("operation", gauge.getId().getTag("operation"),
                            "stage", gauge.getId().getTag("stage"), "active", gauge.value()));
            }
            sample.put("metadataActiveStages", gauges);
            // 已有脱敏快照只含阶段、指纹和计数，不输出查询正文、参数或源端凭据。
            sample.put("activeQueries", server.getBean(QueryMetrics.class).activeQueries());
            new ObjectMapper().writeValue(directory.resolve("sample.json").toFile(), sample);
            System.err.println("Doris验收现场 requestId=" + requestId + " reason=" + reason + " directory=" + directory);
            // Thread.dump_to_file包含虚拟线程；两秒内未完成则停止诊断，不延长被测请求的HTTP期限。
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "jcmd").toString(),
                    Long.toString(ProcessHandle.current().pid()), "Thread.dump_to_file", "-overwrite", "-format=json",
                    directory.resolve("threads.json").toString())
                    .redirectErrorStream(true).redirectOutput(directory.resolve("jcmd.log").toFile()).start();
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            // 诊断失败不能替换原请求结果或暴露异常原文。
            System.err.println("Doris验收现场采集失败 type=" + failure.getClass().getSimpleName());
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            DUMPS.release();
        }
    }
}
