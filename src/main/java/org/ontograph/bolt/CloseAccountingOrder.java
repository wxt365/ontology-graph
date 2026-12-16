package org.ontograph.bolt;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelOutputShutdownEvent;
import io.netty.channel.socket.SocketChannelConfig;
import io.netty.util.ReferenceCountUtil;
import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.ConnectionListener;
import org.neo4j.bolt.protocol.common.connector.listener.ConnectorListener;
import org.neo4j.bolt.protocol.common.handler.HouseKeeperHandler;

/**
 * 协调2026.10.0的逻辑关闭、异步写回调和内存记账：先取消执行，再移除管线并关闭网络。
 * 关闭中的写入明确失败，不伪造发送成功，也不屏蔽官方异常处理和资源断言。
 */
final class CloseAccountingOrder implements ConnectorListener {
    @Override
    public void onConnectionCreated(Connection connection) {
        connection.registerListener(new ConnectionListener() {
            private ClosingPipeline closing;

            @Override
            public void onNetworkPipelineInitialized(ChannelPipeline pipeline) {
                // 让EOF和写失败统一进入关闭协调器，避免Netty在执行仍持有记录缓冲时直接销毁管线。
                pipeline.channel().config().setAutoClose(false);
                if (pipeline.channel().config() instanceof SocketChannelConfig socket) {
                    socket.setAllowHalfClosure(true);
                }
                closing = new ClosingPipeline(connection);
                pipeline.addFirst("ontographCloseOrder", closing);
            }

            @Override
            public void onMarkedForClosure() {
                connection.modifyPipeline((channel, pipeline) -> channel.config().setAutoRead(false));
            }

            @Override
            public void onConnectionClosed(boolean negotiated) {
                connection.modifyPipeline((channel, pipeline) -> {
                    if (closing != null) closing.logicalCloseCompleted(pipeline.context(closing));
                });
            }
        });
    }

    /** 所有集合和状态只在连接的event loop内访问，不阻塞网络线程等待工作线程。 */
    private static final class ClosingPipeline extends ChannelDuplexHandler {
        private final Connection connection;
        private final Set<ChannelPromise> pendingWrites = new HashSet<>();
        private final ArrayList<ChannelPromise> closePromises = new ArrayList<>();
        private boolean closing, logicalClosed, physicalCloseScheduled;
        private ChannelFuture completedClose;

        ClosingPipeline(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext context, Object event) throws Exception {
            if (event instanceof ChannelInputShutdownEvent || event instanceof ChannelOutputShutdownEvent) {
                context.channel().close();
            } else super.userEventTriggered(context, event);
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (closing) {
                ReferenceCountUtil.release(message);
                promise.tryFailure(new ClosedChannelException());
                return;
            }
            if (!promise.isVoid()) {
                pendingWrites.add(promise);
                promise.addListener(ignored -> pendingWrites.remove(promise));
            }
            // 调用方可以因逻辑关闭提前收到失败；底层发送仍须由Netty完成一次。
            // 分开两个promise，避免网络缓冲随后清理时重复完成已失败的原promise。
            var transport = context.newPromise();
            transport.addListener(future -> {
                if (future.isSuccess()) promise.trySuccess();
                else promise.tryFailure(future.cause());
            });
            context.write(message, transport);
        }

        @Override
        public void close(ChannelHandlerContext context, ChannelPromise promise) {
            if (completedClose != null) {
                completePromise(promise, completedClose);
                return;
            }
            closePromises.add(promise);
            if (!closing) {
                closing = true;
                context.channel().config().setAutoRead(false);
                try {
                    if (!connection.isClosed()) connection.close();
                } catch (RuntimeException | Error error) {
                    finishClose(context);
                    throw error;
                } finally {
                    // 唤醒等待写完成的工作线程；实际缓冲仍由原管线和最终网络关闭释放。
                    // 回调此时仍有官方HouseKeeper可处理，不能等移除管线后才使这些写入失败。
                    for (var pending : new ArrayList<>(pendingWrites)) {
                        pending.tryFailure(new ClosedChannelException());
                    }
                }
            }
            if (logicalClosed) finishClose(context);
        }

        private void logicalCloseCompleted(ChannelHandlerContext context) {
            // 官方状态会先变为CLOSED，再关闭事务；只有完成通知才能证明事务和结果已释放。
            logicalClosed = true;
            finishClose(context);
        }

        private void finishClose(ChannelHandlerContext context) {
            if (context == null || physicalCloseScheduled) return;
            physicalCloseScheduled = true;
            // 退出当前解码/回调栈后再移除业务处理器，不能让关闭future提前清零内存记账器。
            context.executor().execute(() -> {
                try {
                    removeBusinessHandlers(context.pipeline(), this);
                } finally {
                    context.close().addListener(future -> {
                        completedClose = (ChannelFuture) future;
                        // 完成通知可能同步触发再次close，先取快照，避免回调重入修改正在遍历的集合。
                        var waiting = new ArrayList<>(closePromises);
                        closePromises.clear();
                        for (var promise : waiting) completePromise(promise, completedClose);
                    });
                }
            });
        }

        private static void completePromise(ChannelPromise promise, ChannelFuture future) {
            if (future.isSuccess()) promise.trySuccess();
            else promise.tryFailure(future.cause());
        }
    }

    private static void removeBusinessHandlers(ChannelPipeline pipeline, ClosingPipeline closeOrder) {
        var names = new ArrayList<>(pipeline.toMap().keySet());
        Collections.reverse(names);
        for (String name : names) {
            var context = pipeline.context(name);
            if (context != null && context.handler() != closeOrder && !(context.handler() instanceof HouseKeeperHandler)) {
                pipeline.remove(name);
            }
        }
    }
}
