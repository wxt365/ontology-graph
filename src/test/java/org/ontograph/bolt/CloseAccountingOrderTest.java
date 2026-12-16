package org.ontograph.bolt;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelOutputShutdownEvent;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.neo4j.bolt.protocol.common.connector.Connector;
import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.ConnectionListener;
import org.neo4j.bolt.protocol.common.fsm.response.NetworkRecordHandler;
import org.neo4j.bolt.protocol.common.handler.HouseKeeperHandler;
import org.neo4j.logging.NullLogProvider;
import org.neo4j.logging.InternalLog;
import org.neo4j.logging.InternalLogProvider;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CloseAccountingOrderTest {
    @Test
    void close_pendingWritesFailAndRepeatedCloseWaitsForActualNetworkClosure() throws Exception {
        try (var fixture = new ClosingFixture()) {
            var queued = new ArrayList<Object>();
            var transportWrites = new ArrayList<ChannelPromise>();
            fixture.channel.pipeline().addFirst("heldWrites", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                    queued.add(message);
                    transportWrites.add(promise);
                }

                @Override
                public void handlerRemoved(ChannelHandlerContext context) {
                    queued.forEach(ReferenceCountUtil::release);
                    queued.clear();
                    for (var promise : transportWrites) {
                        assertTrue(promise.tryFailure(new ClosedChannelException()), "底层发送回调不能被上层提前完成");
                    }
                }
            });
            var buffer = fixture.channel.alloc().buffer(16).writeInt(1);
            var write = fixture.channel.writeAndFlush(buffer);
            assertFalse(write.isDone());
            var closing = fixture.channel.close();
            var repeated = fixture.channel.close();
            assertInstanceOf(ClosedChannelException.class, write.cause());
            assertFalse(write.isSuccess());
            assertFalse(closing.isDone());
            assertFalse(repeated.isDone());
            assertEquals(1, buffer.refCnt(), "底层尚持有的缓冲不能被提前重复释放");
            assertEquals(1, transportWrites.size());
            assertFalse(transportWrites.getFirst().isDone(), "调用方失败不能提前完成底层发送回调");
            var reentered = new ArrayList<ChannelFuture>();
            closing.addListener(ignored -> reentered.add(fixture.channel.close()));
            fixture.completeLogicalClose();
            assertTrue(closing.isSuccess());
            assertTrue(repeated.isSuccess());
            assertEquals(1, reentered.size());
            assertTrue(reentered.getFirst().isSuccess());
            assertEquals(0, buffer.refCnt());
            verify(fixture.connection).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"input", "output"})
    void halfClosure_entersLogicalCleanupAndThenClosesNetwork(String direction) throws Exception {
        try (var fixture = new ClosingFixture()) {
            fixture.channel.pipeline().fireUserEventTriggered(direction.equals("input")
                    ? ChannelInputShutdownEvent.INSTANCE : ChannelOutputShutdownEvent.INSTANCE);
            verify(fixture.connection).close();
            assertTrue(fixture.channel.isOpen());
            fixture.completeLogicalClose();
            assertFalse(fixture.channel.isOpen());
        }
    }

    @Test
    void exception_unexpectedFailureStillReachesOfficialHouseKeeper() throws Exception {
        try (var fixture = new ClosingFixture()) {
            var failure = new IllegalStateException("测试未知错误");
            fixture.channel.pipeline().fireExceptionCaught(failure);
            verify(fixture.log).error(contains("Fatal error occurred"), same(failure));
            verify(fixture.connection).close();
            fixture.completeLogicalClose();
        }
    }

    @Test
    void close_stateClosedWithoutCleanupNotification_doesNotDestroyPipelineEarly() throws Exception {
        try (var fixture = new ClosingFixture()) {
            fixture.closed.set(true);
            var closing = fixture.channel.close();
            fixture.channel.runPendingTasks();
            assertTrue(fixture.channel.isOpen());
            assertFalse(closing.isDone(), "CLOSED状态不等于事务清理已完成");
            fixture.completeLogicalClose();
            assertTrue(closing.isSuccess());
        }
    }

    @Test
    void close_bufferedRecordWaitsForLogicalCleanup_andLateWritesFailBeforePipelineRemoval() throws Exception {
        var connection = mock(Connection.class);
        var connector = mock(Connector.class, RETURNS_DEEP_STUBS);
        when(connection.connector()).thenReturn(connector);
        var listener = ArgumentCaptor.forClass(ConnectionListener.class);
        new CloseAccountingOrder().onConnectionCreated(connection);
        verify(connection).registerListener(listener.capture());
        var closed = new AtomicBoolean();
        when(connection.isClosed()).thenAnswer(call -> closed.get());
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("io.netty.channel.DefaultChannelPipeline");
        var errors = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        errors.start();
        logger.addAppender(errors);
        var channel = new EmbeddedChannel();
        Connection.setAttribute(channel, connection);
        doAnswer(call -> {
            call.<java.util.function.BiConsumer<io.netty.channel.Channel, io.netty.channel.ChannelPipeline>>getArgument(0)
                    .accept(channel, channel.pipeline());
            return null;
        }).when(connection).modifyPipeline(any(java.util.function.BiConsumer.class));
        listener.getValue().onNetworkPipelineInitialized(channel.pipeline());
        channel.pipeline().addLast(HouseKeeperHandler.HANDLER_NAME, new HouseKeeperHandler(NullLogProvider.getInstance()));
        when(connection.allocator()).thenReturn(channel.alloc());
        var writes = new ArrayList<ChannelFuture>();
        var buffers = new ArrayList<ByteBuf>();
        when(connection.write(any())).thenAnswer(call -> {
            Object message = call.getArgument(0);
            if (message instanceof ByteBuf buffer) buffers.add(buffer);
            var future = channel.write(message);
            writes.add(future);
            return future;
        });
        try {
            // 使用官方记录缓冲，精确停在onFailure/close尚未刷新记录的窗口。
            var record = new NetworkRecordHandler(connection, 0, 128, 65536);
            record.onBegin();
            record.onCompleted();
            var closing = channel.close();
            channel.runPendingTasks();
            record.close();
            channel.runPendingTasks();
            assertTrue(errors.list.isEmpty(), () -> "失败回调不应到达管线尾部：" + errors.list);
            verify(connection).close();
            assertTrue(channel.isOpen(), "逻辑执行收尾前不得销毁管线");
            assertFalse(closing.isDone(), "不能提前宣称物理关闭完成");
            assertEquals(2, writes.size(), "官方缓冲记录和消息边界均须完成失败回调");
            for (var write : writes) {
                assertTrue(write.isDone());
                assertFalse(write.isSuccess(), "关闭中的写入不能伪装成发送成功");
                assertInstanceOf(ClosedChannelException.class, write.cause());
            }
            assertTrue(errors.list.isEmpty(), () -> "失败回调不应到达管线尾部：" + errors.list);
            assertTrue(buffers.stream().allMatch(buffer -> buffer.refCnt() == 0));
            closed.set(true);
            listener.getValue().onConnectionClosed(true);
            channel.runPendingTasks();
            assertFalse(channel.isOpen());
            assertTrue(closing.isSuccess());
            assertTrue(errors.list.isEmpty(), () -> "关闭不应产生管线尾异常：" + errors.list);
        } finally {
            closed.set(true);
            listener.getValue().onConnectionClosed(true);
            channel.runPendingTasks();
            channel.finishAndReleaseAll();
            logger.detachAppender(errors);
            errors.stop();
        }
    }

    private static final class ClosingFixture implements AutoCloseable {
        private final Connection connection = mock(Connection.class);
        private final EmbeddedChannel channel = new EmbeddedChannel();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final InternalLog log = mock(InternalLog.class);
        private final ConnectionListener listener;

        ClosingFixture() {
            when(connection.connector()).thenReturn(mock(Connector.class, RETURNS_DEEP_STUBS));
            when(connection.isClosed()).thenAnswer(call -> closed.get());
            Connection.setAttribute(channel, connection);
            doAnswer(call -> {
                call.<java.util.function.BiConsumer<io.netty.channel.Channel, io.netty.channel.ChannelPipeline>>getArgument(0)
                        .accept(channel, channel.pipeline());
                return null;
            }).when(connection).modifyPipeline(any(java.util.function.BiConsumer.class));
            new CloseAccountingOrder().onConnectionCreated(connection);
            var captured = ArgumentCaptor.forClass(ConnectionListener.class);
            verify(connection).registerListener(captured.capture());
            listener = captured.getValue();
            listener.onNetworkPipelineInitialized(channel.pipeline());
            var logs = mock(InternalLogProvider.class);
            when(logs.getLog(HouseKeeperHandler.class)).thenReturn(log);
            channel.pipeline().addLast(HouseKeeperHandler.HANDLER_NAME, new HouseKeeperHandler(logs));
        }

        void completeLogicalClose() {
            closed.set(true);
            listener.onConnectionClosed(true);
            channel.runPendingTasks();
        }

        @Override
        public void close() {
            completeLogicalClose();
            channel.finishAndReleaseAll();
        }
    }
}
