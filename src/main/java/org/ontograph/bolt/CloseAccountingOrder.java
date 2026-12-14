package org.ontograph.bolt;

import org.neo4j.bolt.protocol.common.connector.connection.Connection;
import org.neo4j.bolt.protocol.common.connector.connection.listener.ConnectionListener;
import org.neo4j.bolt.protocol.common.connector.listener.ConnectorListener;
import org.neo4j.bolt.protocol.common.handler.HouseKeeperHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;

import java.util.ArrayList;
import java.util.Collections;

/**
 * 2026.10.0 的关闭兼容处理：把物理关闭推迟到下一轮事件循环，先移除业务管线，再完成关闭通知。
 * 统一覆盖半握手、认证后及执行中关闭，不修改计数、不关闭断言，也不提前删除正常连接的处理器。
 */
final class CloseAccountingOrder implements ConnectorListener {
    @Override
    public void onConnectionCreated(Connection connection) {
        connection.registerListener(new ConnectionListener() {
            @Override
            public void onNetworkPipelineInitialized(ChannelPipeline pipeline) {
                pipeline.addFirst("ontographCloseOrder", new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext context, ChannelPromise promise) {
                        context.channel().config().setAutoRead(false);
                        // ByteToMessageDecoder 在 decode 中被移除时会推迟 handlerRemoved。
                        // 必须等当前解码栈退出后再清理，否则关闭 future 可能先清零记账器。
                        context.executor().execute(() -> {
                            try {
                                removeBusinessHandlers(context.pipeline(), this);
                            } finally {
                                context.close(promise);
                            }
                        });
                    }
                });
            }

            @Override
            public void onMarkedForClosure() {
                connection.modifyPipeline((channel, pipeline) -> channel.config().setAutoRead(false));
            }
        });
    }

    private static void removeBusinessHandlers(ChannelPipeline pipeline, ChannelOutboundHandlerAdapter closeOrder) {
        var names = new ArrayList<>(pipeline.toMap().keySet());
        Collections.reverse(names);
        // 从尾到头移除，残余输入不会被下游业务消费；官方异常处理器继续处理未完成写入的回调。
        for (String name : names) {
            var context = pipeline.context(name);
            if (context != null && context.handler() != closeOrder && !(context.handler() instanceof HouseKeeperHandler))
                pipeline.remove(name);
        }
    }
}
