package org.ontograph.bolt;

import org.neo4j.bolt.protocol.common.BoltProtocol;
import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.AuthenticationProtocolLimiterConnectionListener;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.logging.InternalLogProvider;
import org.neo4j.memory.HeapEstimator;

/** 复用官方认证限制器，仅防止协议选择通知迟于认证完成时重新安装临时限制。 */
final class OrderedAuthenticationLimiter extends AuthenticationProtocolLimiterConnectionListener {
    static final long SHALLOW_SIZE = HeapEstimator.shallowSizeOfInstance(OrderedAuthenticationLimiter.class);
    private static final int ELEMENTS = Config.defaults().get(BoltConnectorInternalSettings.bolt_unauth_connection_max_structure_elements);
    private static final int DEPTH = Config.defaults().get(BoltConnectorInternalSettings.bolt_unauth_connection_max_structure_depth);
    private final Connection connection;
    private boolean authenticated;

    OrderedAuthenticationLimiter(Connection connection, InternalLogProvider logs) {
        super(connection, ELEMENTS, DEPTH, logs);
        this.connection = connection;
        connection.memoryTracker().allocateHeap(SHALLOW_SIZE);
    }

    @Override
    public synchronized void onProtocolSelected(BoltProtocol protocol) {
        // 握手处理器移除时可能释放缓存HELLO，工作线程可先完成认证；两类回调须按实际状态收敛。
        if (!authenticated && connection.loginContext() == null) super.onProtocolSelected(protocol);
    }

    @Override
    public synchronized void onLogon(LoginContext login) {
        authenticated = true;
        super.onLogon(login);
    }

    @Override
    public synchronized void onLogoff() {
        authenticated = false;
        super.onLogoff();
    }

    @Override
    public void onListenerRemoved() {
        connection.memoryTracker().releaseHeap(SHALLOW_SIZE);
    }
}
