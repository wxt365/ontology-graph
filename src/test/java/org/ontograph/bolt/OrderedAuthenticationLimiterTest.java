package org.ontograph.bolt;

import java.util.*;
import java.util.function.Consumer;

import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.neo4j.bolt.protocol.common.BoltProtocol;
import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.AuthenticationProtocolLimiterConnectionListener;
import org.neo4j.bolt.protocol.error.ClientRequestComplexityExceeded;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.logging.NullLogProvider;
import org.neo4j.memory.MemoryTracker;
import org.neo4j.packstream.codec.transport.ChunkFrameDecoder;
import org.neo4j.packstream.io.PackstreamBuf;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用确定性的回调顺序复现迟到安装，避免靠偶发并发负载验证认证边界。 */
class OrderedAuthenticationLimiterTest {
    @Test
    void upstream_protocolSelectedAfterLogin_reproducesFourLevelReinstallation() throws Exception {
        try (var fixture = new Fixture()) {
            var listener = new AuthenticationProtocolLimiterConnectionListener(fixture.connection, 64, 4, NullLogProvider.getInstance());
            listener.onLogon(mock(LoginContext.class));
            listener.onProtocolSelected(mock(BoltProtocol.class));
            assertThrows(ClientRequestComplexityExceeded.class, () -> fixture.channel.writeInbound(message(6)));
        }
    }

    @Test
    void protocolSelected_afterLoginCompletion_doesNotReinstallTemporaryLimiter() throws Exception {
        try (var fixture = new Fixture()) {
            var listener = new OrderedAuthenticationLimiter(fixture.connection, NullLogProvider.getInstance());
            listener.onLogon(mock(LoginContext.class));
            listener.onProtocolSelected(mock(BoltProtocol.class));
            fixture.accept(message(6));
            listener.onListenerRemoved();
            verify(fixture.memory).releaseHeap(OrderedAuthenticationLimiter.SHALLOW_SIZE);
        }
    }

    @Test
    void protocolSelected_withCommittedLoginBeforeListenerNotification_skipsTemporaryLimiter() throws Exception {
        try (var fixture = new Fixture()) {
            when(fixture.connection.loginContext()).thenReturn(mock(LoginContext.class));
            var listener = new OrderedAuthenticationLimiter(fixture.connection, NullLogProvider.getInstance());
            listener.onProtocolSelected(mock(BoltProtocol.class));
            fixture.accept(message(6));
        }
    }

    @Test
    void authentication_beforeAndAfterLogoff_keepsOriginalFourLevelRestriction() throws Exception {
        for (boolean logoff : List.of(false, true)) {
            try (var fixture = new Fixture()) {
                var listener = new OrderedAuthenticationLimiter(fixture.connection, NullLogProvider.getInstance());
                if (logoff) {
                    listener.onLogon(mock(LoginContext.class));
                    listener.onLogoff();
                } else listener.onProtocolSelected(mock(BoltProtocol.class));
                assertThrows(ClientRequestComplexityExceeded.class, () -> fixture.channel.writeInbound(message(6)));
            }
        }
    }

    private static PackstreamBuf message(int depth) throws Exception {
        Object value = 1L;
        for (int index = 0; index < depth; index++) value = List.of(value);
        return PackstreamBuf.wrap(Unpooled.wrappedBuffer(PackStream.encode(1, List.of(Map.of("agent", value)))));
    }

    private static final class Fixture implements AutoCloseable {
        final EmbeddedChannel channel = new EmbeddedChannel();
        final Connection connection = mock(Connection.class);
        final MemoryTracker memory = mock(MemoryTracker.class);

        Fixture() {
            when(connection.memoryTracker()).thenReturn(memory);
            channel.pipeline().addLast(ChunkFrameDecoder.NAME, new ChannelInboundHandlerAdapter());
            doAnswer(call -> {
                call.<Consumer<ChannelPipeline>>getArgument(0).accept(channel.pipeline());
                return null;
            }).when(connection).modifyPipeline(any(Consumer.class));
        }

        void accept(PackstreamBuf message) {
            assertTrue(channel.writeInbound(message));
            PackstreamBuf received = channel.readInbound();
            assertSame(message, received);
            received.release();
        }

        @Override
        public void close() {
            channel.finishAndReleaseAll();
        }
    }
}
