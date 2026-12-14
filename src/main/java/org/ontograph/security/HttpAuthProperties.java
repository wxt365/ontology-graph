package org.ontograph.security;

import java.nio.charset.StandardCharsets;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementServerProperties;

/**
 * HTTP 单服务账号；不复用 Doris 凭据，也不通过 toString 输出密码。
 */
@ConfigurationProperties("graph.http")
public class HttpAuthProperties {
    static final int MAX_USERNAME_BYTES = 128;
    static final int MAX_PASSWORD_BYTES = 72;
    private String username = "";
    private String password = "";
    private long authenticationCacheMillis = 30_000;

    public long getAuthenticationCacheMillis() {
        return authenticationCacheMillis;
    }

    public void setAuthenticationCacheMillis(long value) {
        authenticationCacheMillis = value;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String value) {
        username = value;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String value) {
        password = value;
    }

    public boolean authenticationEnabled() {
        return username != null && !username.isEmpty();
    }

    /**
     * 启动时校验网络边界；未配置账号的公共监听和公开运维监听均不允许启动。
     */
    void validate(ServerProperties server, ManagementServerProperties management) {
        if (authenticationCacheMillis < 0 || authenticationCacheMillis > 60_000)
            throw new IllegalArgumentException("HTTP认证缓存期限必须为0到60000毫秒");
        if (username == null || password == null || username.isEmpty() != password.isEmpty())
            throw new IllegalArgumentException("HTTP 用户名和密码必须同时设置或同时留空");
        if (authenticationEnabled()) {
            if (username.isBlank() || username.indexOf(':') >= 0 || username.codePoints().anyMatch(Character::isISOControl)
                    || username.getBytes(StandardCharsets.UTF_8).length > MAX_USERNAME_BYTES)
                throw new IllegalArgumentException("HTTP 用户名不合法：不能仅含空白、包含冒号或控制字符，UTF-8 最多 128 字节");
            // BCrypt 只接受最多 72 字节。配置与请求都拒绝超长密码，不能让有效前缀绕过比较。
            if (password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES)
                throw new IllegalArgumentException("HTTP 密码不合法：不能仅含空白，UTF-8 最多 72 字节");
        } else if (server.getAddress() == null || !server.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("未配置 HTTP 账号时只允许回环监听");
        }
        Integer port = management.getPort();
        if (port != null && port == -1) return;
        int businessPort = server.getPort() == null ? 8080 : server.getPort();
        if (port == null || port < 0 || port > 65535 || port != 0 && port == businessPort
                || management.getAddress() == null || !management.getAddress().isLoopbackAddress())
            throw new IllegalArgumentException("运维接口必须禁用或使用独立回环端口");
    }
}
