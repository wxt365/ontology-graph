package org.ontograph.bolt;

import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.*;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.AuthToken;
import org.neo4j.kernel.database.PrivilegeDatabaseReference;
import org.neo4j.kernel.api.exceptions.Status;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Map;

/**
 * 单服务账号认证。认证令牌由官方解码，密码按字节校验并在退出前清除令牌中的凭据。
 */
final class BoltAuthManager extends AuthManager {
    private final String username;
    private final byte[] passwordHash;

    BoltAuthManager(BoltProperties properties) {
        username = properties.getUsername();
        passwordHash = hash(properties.getPassword().getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public LoginContext login(Map<String, Object> token, ClientConnectionInfo connection) {
        boolean accepted;
        try {
            accepted = username.isEmpty() || "basic".equals(token.get("scheme"))
                    && username.equals(token.get("principal")) && token.get("credentials") instanceof byte[] bytes
                    && MessageDigest.isEqual(passwordHash, hash(bytes));
        } finally {
            AuthToken.clearCredentials(token);
        }
        var subject = new AuthSubject() {
            @Override
            public AuthenticationResult getAuthenticationResult() {
                return accepted ? AuthenticationResult.SUCCESS : AuthenticationResult.FAILURE;
            }

            @Override
            public boolean hasUsername(String candidate) {
                return accepted && username.equals(candidate);
            }

            @Override
            public String executingUser() {
                return accepted ? username : "";
            }
        };
        return new LoginContext(subject, connection) {
            @Override
            public SecurityContext authorize(IdLookup ids, PrivilegeDatabaseReference database,
                                             AbstractSecurityLog log, long time) {
                if (!accepted) throw new BoltFailure(Status.Security.Unauthorized, "Bolt 认证失败");
                return new SecurityContext(subject, StaticAccessMode.READ, connection, database.name());
            }
        };
    }

    @Override
    public LoginContext impersonate(LoginContext original, String user) {
        throw BoltFailure.unsupported("当前服务未开放用户代理");
    }

    private static byte[] hash(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("运行环境缺少 SHA-256", error);
        }
    }
}
