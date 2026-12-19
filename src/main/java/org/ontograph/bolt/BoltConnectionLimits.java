package org.ontograph.bolt;

import io.netty.channel.*;
import io.netty.buffer.ByteBuf;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.neo4j.bolt.protocol.common.BoltProtocol;
import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.ConnectionListener;
import org.neo4j.bolt.protocol.common.connector.listener.ConnectorListener;
import org.neo4j.bolt.protocol.common.handler.AuthenticationProtocolLimiterHandler;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.logging.InternalLogProvider;
import org.neo4j.packstream.codec.transport.ChunkFrameDecoder;
import org.neo4j.packstream.error.reader.LimitExceededException;

import java.util.List;
import java.util.concurrent.*;

/**
 * 在官方连接扩展点设置连接数、空闲、消息大小/深度及半包期限；不自行实现协议编解码。
 */
final class BoltConnectionLimits implements ConnectorListener {
    private final Semaphore connections;
    private final BoltProperties properties;
    private final InternalLogProvider logs;
    private final BoltMetrics metrics;

    BoltConnectionLimits(BoltProperties properties, InternalLogProvider logs, BoltMetrics metrics) {
        connections = new Semaphore(properties.getMaxConnections());
        this.properties = properties;
        this.logs = logs;
        this.metrics = metrics;
    }

    @Override
    public void onConnectionCreated(Connection connection) {
        if (!connections.tryAcquire()) {
            metrics.rejectConnection();
            // 等本轮初始化完成后再关闭，保证所有处理器都经过统一关闭清理。
            connection.modifyPipeline((channel, pipeline) -> channel.eventLoop().execute(connection::close));
            return;
        }
        var lease = metrics.connection();
        try {
            connection.registerListener(new OrderedAuthenticationLimiter(connection, logs));
            connection.registerListener(new ConnectionListener() {
                private volatile ScheduledFuture<?> authDeadline;
                private volatile boolean authenticated;

                @Override
                public void onConnectionClosed(boolean negotiated) {
                    if (authDeadline != null) authDeadline.cancel(false);
                    if (lease.close()) connections.release();
                }

                @Override
                public void onNetworkPipelineInitialized(ChannelPipeline pipeline) {
                    connection.modifyPipeline((channel, ignored) -> {
                        if (!loggedIn()) authDeadline = channel.eventLoop()
                                .schedule(connection::close, properties.getAuthTimeoutMs(), TimeUnit.MILLISECONDS);
                    });
                    pipeline.addFirst("ontographIdle", new IdleStateHandler(0, 0, properties.getIdleTimeoutMs(), TimeUnit.MILLISECONDS));
                    pipeline.addLast("ontographIdleClose", new ChannelInboundHandlerAdapter() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext context, Object event) {
                            if (event instanceof IdleStateEvent) connection.close();
                            else context.fireUserEventTriggered(event);
                        }
                    });
                }

                @Override
                public void onProtocolSelected(BoltProtocol protocol) {
                    configureInbound();
                }

                @Override
                public void onLogon(LoginContext login) {
                    authenticated = true;
                    lease.authenticate();
                    if (authDeadline != null) authDeadline.cancel(false);
                    configureInbound();
                }

                @Override
                public void onResponseFailed(org.neo4j.bolt.protocol.common.message.Error error) {
                    // 官方调度拒绝路径会发送失败并强制关闭。这里提前关闭会使连接进入CLOSING，
                    // 导致后续强制关闭返回；被拒绝的任务不会执行，连接及额度因而无法回收。
                    if (error.status() == Status.Request.NoThreadsAvailable) return;
                    // 已无法信任消息边界的输入不留在 FAILED 状态等待恢复；先刷出失败响应，再关闭连接。
                    if (!authenticated || malformed(error.cause())) connection.modifyPipeline((channel, pipeline) -> {
                        channel.config().setAutoRead(false);
                        channel.writeAndFlush(io.netty.buffer.Unpooled.EMPTY_BUFFER).addListener(ignored -> connection.close());
                    });
                }

                private boolean loggedIn() {
                    return authenticated || connection.loginContext() != null;
                }

                private void configureInbound() {
                    connection.modifyPipeline(pipeline -> {
                        // 在事件循环实际修改时读取认证状态，迟到的协议选择回调不能降回8KiB认证阶段。
                        boolean loggedIn = loggedIn();
                        long limit = loggedIn ? properties.getMaxMessageBytes() : 8192;
                        var previous = pipeline.get(ChunkFrameDecoder.class);
                        if (previous != null) pipeline.replace(previous, ChunkFrameDecoder.NAME,
                                new DeadlineDecoder(limit, logs, properties.getMessageTimeoutMs(), connection));
                        if (loggedIn && pipeline.get("ontographStructureLimit") == null)
                            pipeline.addAfter(ChunkFrameDecoder.NAME, "ontographStructureLimit",
                                    new AuthenticationProtocolLimiterHandler(8192, 32));
                    });
                }
            });
        } catch (RuntimeException | Error error) {
            if (lease.close()) connections.release();
            throw error;
        }
    }

    private static boolean malformed(Throwable error) {
        while (error != null) {
            if (error instanceof org.neo4j.packstream.error.reader.PackstreamReaderException) return true;
            error = error.getCause();
        }
        return false;
    }

    /**
     * 沿用官方分块解析，只为未完成消息增加总截止时间，缓慢滴入字节不能无限延长它。
     */
    private static final class DeadlineDecoder extends ChunkFrameDecoder {
        private final int timeoutMs;
        private final Connection connection;
        private ScheduledFuture<?> deadline;

        DeadlineDecoder(long bytes, InternalLogProvider logs, int timeoutMs, Connection connection) {
            super(bytes, logs);
            this.timeoutMs = timeoutMs;
            this.connection = connection;
        }

        @Override
        protected void decode(ChannelHandlerContext context, ByteBuf input, List<Object> output) throws LimitExceededException {
            int before = output.size();
            super.decode(context, input, output);
            if (output.size() > before || !input.isReadable()) clearDeadline();
            if (input.isReadable() && deadline == null)
                deadline = context.executor().schedule(connection::close, timeoutMs, TimeUnit.MILLISECONDS);
        }

        private void clearDeadline() {
            if (deadline != null) {
                deadline.cancel(false);
                deadline = null;
            }
        }

        @Override
        protected void handlerRemoved0(ChannelHandlerContext context) throws Exception {
            clearDeadline();
            super.handlerRemoved0(context);
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            clearDeadline();
            super.channelInactive(context);
        }
    }
}
