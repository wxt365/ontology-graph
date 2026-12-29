package org.ontograph.metadata.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;

/**
 * 只读升级预检；逐个核对部署方列出的直连实例，不登记能力、不冻结节点，也不授权写入。
 */
public final class RuntimeCapabilityReview {
    private static final ObjectMapper JSON = Schema.strictMapper(new ObjectMapper());
    private static final int MAX_BYTES = 64 * 1024;

    private RuntimeCapabilityReview() {
    }

    public record Target(String name, URI baseUrl, String expectedInstanceId) {
        public Target {
            MappingStore.validateGraph(name);
            SchemaPublication.validateId(expectedInstanceId);
            if (baseUrl == null || !Set.of("http", "https").contains(baseUrl.getScheme())
                    || baseUrl.getHost() == null || baseUrl.getPort() < 1 || baseUrl.getPort() > 65535
                    || baseUrl.getUserInfo() != null || baseUrl.getQuery() != null || baseUrl.getFragment() != null
                    || !(baseUrl.getPath().isEmpty() || baseUrl.getPath().equals("/"))) {
                throw new IllegalArgumentException("预检须使用含显式端口的HTTP(S)根地址，不能附带凭据");
            }
        }
    }

    public record Specification(int format, long timeoutMs, long requestTimeoutMs, List<Target> nodes) {
        public Specification {
            if (format != 1 || timeoutMs < 1000 || timeoutMs > 300000
                    || requestTimeoutMs < 100 || requestTimeoutMs > 10000
                    || nodes == null || nodes.isEmpty() || nodes.size() > 256) {
                throw new IllegalArgumentException("预检格式、期限或节点数量不合法");
            }
            nodes = List.copyOf(nodes);
            var names = new HashSet<String>();
            var addresses = new HashSet<String>();
            var instances = new HashSet<String>();
            for (var node : nodes) {
                String address = node.baseUrl().getScheme() + "://"
                        + node.baseUrl().getHost().toLowerCase(Locale.ROOT) + ":" + node.baseUrl().getPort();
                if (!names.add(node.name()) || !addresses.add(address) || !instances.add(node.expectedInstanceId())) {
                    throw new IllegalArgumentException("预检节点名称、直连地址和预期启动代次必须分别唯一");
                }
            }
        }
    }

    public record Observation(String name, String observedAt, String instanceId, String state,
                              List<String> configuredNodes, List<String> readerCapabilities, String code) {
    }

    public record Assessment(int format, String snapshotDigest, List<String> requiredCapabilities,
                             String targetsDigest, String startedAt, String finishedAt,
                             boolean passed, List<Observation> nodes) {
    }

    public record Report(String digest, Assessment assessment) {
    }

    /**
     * 凭据只用于本次HTTP请求；不会出现在目标摘要、报告或错误详情中。
     */
    public static Report review(Path bundle, Path targets, String username, String password) throws IOException {
        String authorization = authorization(username, password);
        Specification specification;
        if (!Files.isRegularFile(targets, LinkOption.NOFOLLOW_LINKS) || Files.size(targets) > MAX_BYTES) {
            throw new IOException("预检配置缺失、不合法或超过64 KiB");
        }
        try (var input = Files.newInputStream(targets)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException();
            specification = JSON.readValue(bytes, Specification.class);
            if (specification == null) throw new IOException();
        } catch (IOException | IllegalArgumentException error) {
            throw new IOException("预检配置JSON、字段或节点边界不合法");
        }
        var snapshot = MetadataSnapshots.reviewImport(bundle);
        String startedAt = Instant.now().toString();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(specification.timeoutMs());
        var observations = new ArrayList<Observation>();
        var instances = new HashSet<String>();
        var expectedNames = specification.nodes().stream().map(Target::name)
                .collect(java.util.stream.Collectors.toSet());
        var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(specification.requestTimeoutMs()))
                .proxy(new ProxySelector() {
                    @Override
                    public List<Proxy> select(URI uri) {
                        return List.of(Proxy.NO_PROXY);
                    }

                    @Override
                    public void connectFailed(URI uri, SocketAddress address, IOException error) {
                    }
                }).build();
        try {
            for (var target : specification.nodes()) {
                long remaining = deadline - System.nanoTime();
                String observedAt = Instant.now().toString();
                if (remaining <= 0) {
                    observations.add(failed(target, observedAt, "TIME_BUDGET_EXHAUSTED"));
                    continue;
                }
                long budget = Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(specification.requestTimeoutMs()));
                var request = HttpRequest.newBuilder(target.baseUrl().resolve("/runtime/capabilities"))
                        .timeout(Duration.ofNanos(budget)).header("Accept", "application/json")
                        .header("Cache-Control", "no-cache");
                if (authorization != null) request.header("Authorization", authorization);
                var pending = client.sendAsync(request.GET().build(), info -> new BoundedBody());
                try {
                    // 等待完整有界正文，覆盖响应头之后的慢读；不只依赖socket空闲期限。
                    var response = pending.get(budget, TimeUnit.NANOSECONDS);
                    if (response.statusCode() != 200) {
                        observations.add(failed(target, observedAt, "HTTP_" + response.statusCode()));
                    } else if (!response.headers().firstValue("Content-Type").orElse("")
                            .toLowerCase(Locale.ROOT).split(";", 2)[0].trim().equals("application/json")) {
                        observations.add(failed(target, observedAt, "INVALID_CONTENT_TYPE"));
                    } else {
                        observations.add(observe(target, observedAt, response.body(),
                                snapshot.requiredCapabilities(), instances, expectedNames));
                    }
                } catch (TimeoutException error) {
                    observations.add(failed(target, observedAt, "TIMEOUT"));
                } catch (ExecutionException error) {
                    String code = error.getCause() instanceof java.net.http.HttpTimeoutException ? "TIMEOUT"
                            : error.getCause() instanceof BodyLimitException ? "RESPONSE_TOO_LARGE" : "TRANSPORT_ERROR";
                    observations.add(failed(target, observedAt, code));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException("运行能力预检被中断");
                } finally {
                    pending.cancel(true);
                }
            }
        } finally {
            client.shutdownNow();
        }
        var assessment = new Assessment(1, snapshot.snapshot().digest(), snapshot.requiredCapabilities(),
                hash(JSON.writeValueAsBytes(specification)), startedAt, Instant.now().toString(),
                observations.stream().allMatch(node -> node.code().equals("SUPPORTED")), List.copyOf(observations));
        return new Report(hash(JSON.writeValueAsBytes(assessment)), assessment);
    }

    private static Observation observe(Target target, String at, byte[] bytes, List<String> required,
                                       Set<String> instances, Set<String> expectedNames) {
        try {
            JsonNode node = JSON.readTree(bytes);
            var fields = new HashSet<String>();
            if (node == null || !node.isObject()) throw new IOException();
            node.fieldNames().forEachRemaining(fields::add);
            int format = node.path("format").asInt();
            if (format == 2) {
                var mapping = node.path("mappingCapabilities");
                if (!fields.remove("mappingCapabilities") || !mapping.isArray() || mapping.size() > 128)
                    throw new IOException();
                var unique = new HashSet<String>();
                for (var item : mapping) {
                    if (!item.isTextual() || !item.textValue().matches("[a-z][a-zA-Z0-9]{0,63}")
                            || !unique.add(item.textValue())) throw new IOException();
                }
            }
            if (!fields.equals(Set.of("format", "instanceId", "clustered", "node", "configuredNodes",
                    "state", "readerCapabilities"))
                    || !node.get("format").isIntegralNumber() || !node.get("format").canConvertToInt()
                    || (format != 1 && format != 2)
                    || !node.get("clustered").isBoolean() || !node.get("instanceId").isTextual()
                    || !node.get("state").isTextual() || !node.get("readerCapabilities").isArray()
                    || !node.get("configuredNodes").isArray() || node.get("configuredNodes").size() > 256
                    || node.get("readerCapabilities").size() > 128) throw new IOException();
            String instance = node.get("instanceId").textValue(), state = node.get("state").textValue();
            SchemaPublication.validateId(instance);
            if (!Set.of("STARTING", "READY", "DRAINING", "UNAVAILABLE", "STOPPING").contains(state)) {
                throw new IOException();
            }
            var configured = new java.util.TreeSet<String>();
            for (var name : node.get("configuredNodes")) {
                if (!name.isTextual() || !name.textValue().matches("[a-z][a-z0-9-]{0,63}")
                        || !configured.add(name.textValue())) throw new IOException();
            }
            var readers = new java.util.TreeSet<String>();
            for (var capability : node.get("readerCapabilities")) {
                if (!capability.isTextual() || !capability.textValue().matches("[a-z][a-z0-9-]{0,63}")
                        || !readers.add(capability.textValue())) throw new IOException();
            }
            if (node.get("clustered").booleanValue()
                    ? !node.get("node").isTextual() || !target.name().equals(node.get("node").textValue())
                      || configured.size() < 2 || !configured.contains(target.name())
                    : !node.get("node").isNull() || !configured.isEmpty()) throw new IOException();
            String code = !instances.add(instance) ? "DUPLICATE_INSTANCE"
                    : !target.expectedInstanceId().equals(instance) ? "INSTANCE_CHANGED"
                      : node.get("clustered").booleanValue() && !configured.equals(expectedNames) ? "TOPOLOGY_MISMATCH"
                        : !Set.of("READY", "DRAINING").contains(state) ? "STATE_NOT_READY"
                          : !readers.containsAll(required) ? "UNSUPPORTED_CAPABILITY" : "SUPPORTED";
            // 诊断只保留本工具识别的能力，不能把未知响应字段作为日志内容带回部署报告。
            var recognized = readers.stream().filter(MetadataReaderFloor.supportedCapabilities()::contains).toList();
            return new Observation(target.name(), at, instance, state, List.copyOf(configured), recognized, code);
        } catch (IOException | IllegalArgumentException error) {
            return failed(target, at, "INVALID_RESPONSE");
        }
    }

    private static Observation failed(Target node, String at, String code) {
        return new Observation(node.name(), at, null, null, List.of(), List.of(), code);
    }

    private static String authorization(String username, String password) {
        if (username == null || password == null || username.isEmpty() != password.isEmpty()) {
            throw new IllegalArgumentException("预检HTTP账号和密码必须同时提供或同时留空");
        }
        if (username.isEmpty()) return null;
        if (username.isBlank() || username.contains(":") || username.codePoints().anyMatch(Character::isISOControl)
                || username.getBytes(StandardCharsets.UTF_8).length > 128 || password.isBlank()
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("预检HTTP账号或密码不合法");
        }
        return "Basic " + Base64.getEncoder().encodeToString(
                (username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM缺少SHA-256", error);
        }
    }

    /**
     * 超过预算立即取消订阅，既不把未知正文写到磁盘，也不先无界缓冲再检查长度。
     */
    private static final class BodyLimitException extends IOException {
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (var item : items) {
                if (item.remaining() > MAX_BYTES - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new BodyLimitException());
                    return;
                }
                byte[] value = new byte[item.remaining()];
                item.get(value);
                bytes.writeBytes(value);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
