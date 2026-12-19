package org.ontograph.bolt;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.bolt.protocol.common.BoltProtocol;
import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.ConnectionListener;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.logging.NullLogProvider;
import org.neo4j.memory.MemoryTracker;
import org.neo4j.packstream.codec.transport.ChunkFrameDecoder;
import org.neo4j.packstream.io.PackstreamBuf;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 协议选择/管线初始化通知迟到时，已认证连接不能重新套用认证尺寸及认证期限。 */
class BoltConnectionLimitsOrderTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void login_andProtocolSelectionInEitherOrder_preserveBusinessDepthBytesAndAuthenticationDeadline(boolean loginFirst) throws Exception {
        var connection = mock(Connection.class);
        when(connection.memoryTracker()).thenReturn(mock(MemoryTracker.class));
        var listeners = new ArrayList<ConnectionListener>();
        doAnswer(call -> { listeners.add(call.getArgument(0)); return null; }).when(connection).registerListener(any());
        var properties = new BoltProperties();
        properties.setAuthTimeoutMs(100);
        properties.setIdleTimeoutMs(60000);
        var channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast(ChunkFrameDecoder.NAME,
                    new ChunkFrameDecoder(8192, NullLogProvider.getInstance()));
            doAnswer(call -> {
                call.<Consumer<ChannelPipeline>>getArgument(0).accept(channel.pipeline());
                return null;
            }).when(connection).modifyPipeline(any(Consumer.class));
            doAnswer(call -> {
                call.<BiConsumer<Channel, ChannelPipeline>>getArgument(0).accept(channel, channel.pipeline());
                return null;
            }).when(connection).modifyPipeline(any(BiConsumer.class));
            new BoltConnectionLimits(properties, NullLogProvider.getInstance(), BoltMetrics.NONE).onConnectionCreated(connection);
            assertEquals(2, listeners.size());
            var login = mock(LoginContext.class);
            if (loginFirst) listeners.forEach(listener -> listener.onLogon(login));
            listeners.forEach(listener -> listener.onNetworkPipelineInitialized(channel.pipeline()));
            listeners.forEach(listener -> listener.onProtocolSelected(mock(BoltProtocol.class)));
            if (!loginFirst) listeners.forEach(listener -> listener.onLogon(login));
            Object nested = "x".repeat(9000);
            for (int index = 0; index < 6; index++) nested = List.of(nested);
            byte[] payload = PackStream.encode(0x10, List.of("query", Map.of("options", nested), Map.of()));
            var frame = Unpooled.buffer(payload.length + 4).writeShort(payload.length).writeBytes(payload).writeShort(0);
            assertTrue(channel.writeInbound(frame), "认证后的合法负载不能退回8KiB/4层限制");
            PackstreamBuf observed = channel.readInbound();
            assertNotNull(observed);
            observed.release();
            channel.advanceTimeBy(200, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            verify(connection, never()).close();
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
