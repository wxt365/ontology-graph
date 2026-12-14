package org.ontograph.bolt;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Bolt 使用独立 TCP 端口。连接上限限制同时驻留的驱动会话数量。
 */
@Validated
@ConfigurationProperties("graph.bolt")
public class BoltProperties {
    private boolean enabled = true;
    @NotBlank
    private String address = "127.0.0.1";
    @Min(0)
    @Max(65535)
    private int port = 7687;
    @NotBlank
    private String defaultGraph = "default";
    @NotNull
    private String username = "";
    @NotNull
    private String password = "";
    @Min(1)
    @Max(1024)
    private int maxConnections = 32;
    @Min(1000)
    private int idleTimeoutMs = 300000;
    @Min(1)
    @Max(256)
    private int workerThreads = 8;
    @Min(1)
    @Max(1024)
    private int maxBufferedResults = 8;
    @Min(100)
    @Max(300000)
    private int authTimeoutMs = 10000;
    @Min(100)
    @Max(300000)
    private int messageTimeoutMs = 10000;
    @Min(30000)
    @Max(300000)
    private int writeTimeoutMs = 30000;
    @Min(1000)
    @Max(60000)
    private int shutdownTimeoutMs = 15000;
    @Min(1024)
    @Max(1048576)
    private int maxMessageBytes = 1048576;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getDefaultGraph() {
        return defaultGraph;
    }

    public void setDefaultGraph(String defaultGraph) {
        this.defaultGraph = defaultGraph;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getMaxConnections() {
        return maxConnections;
    }

    public void setMaxConnections(int maxConnections) {
        this.maxConnections = maxConnections;
    }

    public int getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    public void setIdleTimeoutMs(int idleTimeoutMs) {
        this.idleTimeoutMs = idleTimeoutMs;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int value) {
        workerThreads = value;
    }

    public int getMaxBufferedResults() {
        return maxBufferedResults;
    }

    public void setMaxBufferedResults(int value) {
        maxBufferedResults = value;
    }

    public int getAuthTimeoutMs() {
        return authTimeoutMs;
    }

    public void setAuthTimeoutMs(int value) {
        authTimeoutMs = value;
    }

    public int getMessageTimeoutMs() {
        return messageTimeoutMs;
    }

    public void setMessageTimeoutMs(int value) {
        messageTimeoutMs = value;
    }

    public int getWriteTimeoutMs() {
        return writeTimeoutMs;
    }

    public void setWriteTimeoutMs(int value) {
        writeTimeoutMs = value;
    }

    public int getShutdownTimeoutMs() {
        return shutdownTimeoutMs;
    }

    public void setShutdownTimeoutMs(int value) {
        shutdownTimeoutMs = value;
    }

    public int getMaxMessageBytes() {
        return maxMessageBytes;
    }

    public void setMaxMessageBytes(int value) {
        maxMessageBytes = value;
    }

    /**
     * 直接构造服务和 Spring 启动都执行同一组配置校验。
     */
    void validate() {
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var failures = factory.getValidator().validate(this);
            if (!failures.isEmpty())
                throw new IllegalArgumentException(failures.iterator().next().getPropertyPath() + " 配置不合法");
        }
        if (username.isEmpty() != password.isEmpty())
            throw new IllegalArgumentException("Bolt 用户名和密码必须同时设置或同时留空");
        if (!BoltServer.validGraph(defaultGraph)) throw new IllegalArgumentException("Bolt 默认图名称不合法");
    }
}
