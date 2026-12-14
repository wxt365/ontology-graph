package org.ontograph.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementServerProperties;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class HttpAuthPropertiesTest {
    private ServerProperties server(String address) throws Exception {
        var server = new ServerProperties();
        server.setAddress(InetAddress.getByName(address));
        server.setPort(8080);
        return server;
    }

    private ManagementServerProperties management(String address, Integer port) throws Exception {
        var management = new ManagementServerProperties();
        management.setAddress(address == null ? null : InetAddress.getByName(address));
        management.setPort(port);
        return management;
    }

    private HttpAuthProperties credentials(String username, String password) {
        var properties = new HttpAuthProperties();
        properties.setUsername(username);
        properties.setPassword(password);
        return properties;
    }

    @Test
    void validate_anonymousRequiresLoopbackAndIndependentManagement() throws Exception {
        var properties = new HttpAuthProperties();
        var management = management("127.0.0.1", 8081);
        properties.validate(server("127.0.0.1"), management);
        properties.validate(server("::1"), management);
        assertFalse(properties.authenticationEnabled());
        for (String address : new String[]{"0.0.0.0", "::", "192.0.2.10"})
            assertThrows(IllegalArgumentException.class, () -> properties.validate(server(address), management));
        var unset = new ServerProperties();
        assertThrows(IllegalArgumentException.class, () -> properties.validate(unset, management));
        properties.validate(server("127.0.0.1"), management(null, -1));
    }

    @Test
    void validate_credentialsArePairedAndNeverEchoed() throws Exception {
        for (var properties : new HttpAuthProperties[]{credentials("u", ""), credentials("", "test-secret"), credentials(null, "test-secret"),
                credentials("u", null), credentials("bad:name", "test-secret"), credentials("bad\nname", "test-secret"),
                credentials(" ", "test-secret"), credentials("u", " "), credentials("u", "test-secret".repeat(10))}) {
            var error = assertThrows(IllegalArgumentException.class, () -> properties.validate(server("127.0.0.1"), management("127.0.0.1", 8081)));
            assertFalse(error.getMessage().contains("test-secret"));
            assertFalse(properties.toString().contains("test-secret"));
        }
    }

    @Test
    void validate_passwordLimitUsesUtf8BytesAndAllowsAuthenticatedPublicBinding() throws Exception {
        var properties = credentials("服务账号", "密".repeat(24));
        properties.validate(server("0.0.0.0"), management("::1", 8081));
        assertTrue(properties.authenticationEnabled());
        properties.setPassword("密".repeat(25));
        assertThrows(IllegalArgumentException.class, () -> properties.validate(server("127.0.0.1"), management("::1", 8081)));
        properties.setPassword("p");
        properties.setUsername("x".repeat(129));
        assertThrows(IllegalArgumentException.class, () -> properties.validate(server("127.0.0.1"), management("127.0.0.1", 8081)));
    }

    @Test
    void validate_managementMustBeDisabledOrIndependentLoopbackEvenWithCredentials() throws Exception {
        var properties = credentials("service", "test-secret");
        for (var management : new ManagementServerProperties[]{management(null, 8081), management("0.0.0.0", 8081),
                management("127.0.0.1", 8080), management("127.0.0.1", null)})
            assertThrows(IllegalArgumentException.class, () -> properties.validate(server("127.0.0.1"), management));
        properties.validate(server("127.0.0.1"), management(null, -1));
        var ephemeral = server("127.0.0.1");
        ephemeral.setPort(0);
        properties.validate(ephemeral, management("127.0.0.1", 0));
    }
}
