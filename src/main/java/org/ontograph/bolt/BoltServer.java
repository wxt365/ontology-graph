package org.ontograph.bolt;

import java.io.IOException;
import java.net.InetAddress;
import java.time.*;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.neo4j.bolt.protocol.common.connector.admissioncontrol.ConnectionAdmissionControlTrackerFactory;
import org.neo4j.bolt.tx.TransactionManagerImpl;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.*;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings.ConfiguredProtocolVersion;
import org.neo4j.configuration.helpers.SocketAddress;
import org.neo4j.dbms.identity.*;
import org.neo4j.internal.kernel.api.security.CommunitySecurityLog;
import org.neo4j.kernel.api.net.NetworkConnectionTracker;
import org.neo4j.kernel.database.DefaultDatabaseResolver;
import org.neo4j.kernel.impl.factory.DbmsInfo;
import org.neo4j.kernel.impl.scheduler.JobSchedulerFactory;
import org.neo4j.logging.internal.SimpleLogService;
import org.neo4j.memory.MemoryPools;
import org.neo4j.monitoring.Monitors;
import org.neo4j.scheduler.JobScheduler;
import org.neo4j.time.Clocks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import org.ontograph.service.GraphService;
import org.ontograph.cluster.WorkAdmission;

/**
 * Spring 管理的官方 Bolt 服务。只装配协议层，业务查询通过 Doris SPI 执行。
 */
@Component
@EnableConfigurationProperties(BoltProperties.class)
public final class BoltServer {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BoltServer.class);
    private final GraphService service;
    private final BoltProperties properties;
    private final BoltMetrics metrics;
    private final WorkAdmission admission;
    private org.neo4j.bolt.BoltServer server;
    private JobScheduler scheduler;
    private ConnectorPortRegister ports;
    private volatile boolean running;

    public BoltServer(GraphService service, BoltProperties properties) {
        this(service, properties, BoltMetrics.NONE);
    }

    public BoltServer(GraphService service, BoltProperties properties, BoltMetrics metrics) {
        this(service, properties, metrics, null);
    }

    @Autowired
    public BoltServer(GraphService service, BoltProperties properties, BoltMetrics metrics, WorkAdmission admission) {
        this.service = service;
        this.properties = properties;
        this.metrics = metrics;
        this.admission = admission;
    }

    @PostConstruct
    public synchronized void start() throws IOException {
        if (!properties.isEnabled()) return;
        if (server != null) throw new IllegalStateException("Bolt 服务已启动");
        properties.validate();
        var address = InetAddress.getByName(properties.getAddress());
        if (properties.getUsername().isEmpty() && !address.isLoopbackAddress())
            throw new IllegalArgumentException("未设置 Bolt 认证时只允许监听回环地址");
        var logProvider = new BoltLogProvider();
        var logService = new SimpleLogService(logProvider);
        var clock = Clocks.nanoClock();
        ports = new ConnectorPortRegister();
        var dependencies = new Dependencies();
        var disabled = new DisabledNeo4jServices();
        var identity = new ServerId(UUID.randomUUID());
        dependencies.satisfyDependency((ServerIdentity) () -> identity);
        dependencies.satisfyDependency(disabled);
        var config = Config.newBuilder()
                .set(BoltConnector.enabled, true)
                .set(BoltConnector.listen_address, new SocketAddress(address.getHostAddress(), properties.getPort()))
                .set(BoltConnector.encryption_level, BoltConnector.EncryptionLevel.DISABLED)
                .set(BoltConnector.enable_discovery, false)
                .set(BoltConnector.enable_unix_socket, false)
                .set(GraphDatabaseSettings.routing_enabled, false)
                .set(BoltConnectorInternalSettings.enable_local_connector, false)
                .set(BoltConnectorInternalSettings.use_native_transport, false)
                .set(BoltConnectorInternalSettings.min_protocol_version, new ConfiguredProtocolVersion(5, 0))
                .set(BoltConnectorInternalSettings.max_protocol_version, new ConfiguredProtocolVersion(5, 0))
                .set(BoltConnector.thread_pool_min_size, 1)
                .set(BoltConnector.thread_pool_max_size, properties.getWorkerThreads())
                .set(BoltConnectorInternalSettings.unsupported_thread_pool_queue_size, 0)
                // 关闭兼容处理中会先移除管线，认证总期限由连接监听器关闭，避免官方定时器关闭后再抛异常。
                .set(BoltConnectorInternalSettings.unsupported_bolt_unauth_connection_timeout, Duration.ZERO)
                // 使用同一官方限制器及其默认认证阈值，由有序监听器接管安装/移除，避免认证完成后的迟到安装。
                .set(BoltConnectorInternalSettings.bolt_unauth_connection_max_structure_elements, 0)
                .set(BoltConnectorInternalSettings.bolt_unauth_connection_max_structure_depth, 0)
                .set(BoltConnectorInternalSettings.bolt_inbound_message_throttle_low_water_mark, 2)
                .set(BoltConnectorInternalSettings.bolt_inbound_message_throttle_high_water_mark, 8)
                .set(BoltConnectorInternalSettings.bolt_outbound_buffer_throttle_max_duration, Duration.ofMillis(properties.getWriteTimeoutMs()))
                .set(BoltConnectorInternalSettings.connection_shutdown_wait_time, Duration.ofMillis(properties.getShutdownTimeoutMs()))
                .set(BoltConnectorInternalSettings.thread_pool_shutdown_wait_time, Duration.ofMillis(properties.getShutdownTimeoutMs()))
                .set(GraphDatabaseInternalSettings.netty_server_shutdown_quiet_period, Duration.ZERO)
                .set(GraphDatabaseInternalSettings.netty_server_shutdown_timeout, Duration.ofMillis(properties.getShutdownTimeoutMs()))
                .build();
        var auth = new BoltAuthManager(properties);
        try {
            // 从首个有生命周期的资源开始统一清理，构造或初始化失败也不能留下调度线程。
            scheduler = JobSchedulerFactory.createInitialisedScheduler(clock, logProvider);
            server = new org.neo4j.bolt.BoltServer(DbmsInfo.COMMUNITY, scheduler, ports, NetworkConnectionTracker.NO_OP,
                    new TransactionManagerImpl(new DorisBoltDatabase(service, properties.getMaxBufferedResults(), metrics, admission), Clock.systemUTC()),
                    config, clock, new Monitors(), logService, dependencies, auth, auth, auth, new MemoryPools(),
                    (database, user, context, defaultDatabase) -> {
                        throw BoltFailure.unsupported("请使用 bolt:// 直连，当前未提供集群路由");
                    },
                    DefaultDatabaseResolver.constant(properties.getDefaultGraph()), ConnectionAdmissionControlTrackerFactory.noop(),
                    new CommunitySecurityLog(logProvider.getLog("org.ontograph.bolt.security")));
            server.init();
            server.getConnectors().forEach(connector -> {
                connector.registerListener(new CloseAccountingOrder());
                connector.registerListener(new BoltConnectionLimits(properties, logProvider, metrics));
            });
            server.start();
            running = true;
            LOG.info("官方 Bolt 5.0 监听 {}:{}", address.getHostAddress(), port());
        } catch (Exception error) {
            try {
                stop();
            } catch (Exception cleanup) {
                error.addSuppressed(cleanup);
            }
            throw new IOException("官方 Bolt 服务启动失败", error);
        }
    }

    public synchronized int port() {
        return running ? ports.getLocalAddress(ConnectorType.BOLT).getPort() : -1;
    }

    /**
     * 就绪探针不获取生命周期锁，避免停机等待在途查询时阻塞健康请求。
     */
    public boolean isRunning() {
        return running;
    }

    @PreDestroy
    public synchronized void stop() throws IOException {
        var current = server;
        var jobs = scheduler;
        server = null;
        scheduler = null;
        running = false;
        Exception failed = null;
        try {
            if (current != null) {
                try {
                    current.stop();
                } catch (Exception error) {
                    failed = error;
                }
                // 即使 stop 失败也继续释放资源，同时保留首个失败，避免后续异常覆盖根因。
                try {
                    current.shutdown();
                } catch (Exception error) {
                    if (failed == null) failed = error;
                    else failed.addSuppressed(error);
                }
            }
        } finally {
            if (jobs != null) {
                try {
                    jobs.close();
                } catch (Exception error) {
                    if (failed == null) failed = error;
                    else failed.addSuppressed(error);
                }
            }
        }
        if (failed != null) throw new IOException("官方 Bolt 服务关闭失败", failed);
    }

    static boolean validGraph(String graph) {
        return graph != null && graph.matches("[a-z][a-z0-9-]{0,63}");
    }
}
