package org.ontograph.metadata;

/**
 * 可向调用方明确报告的元数据状态；磁盘或 Doris 异常仍保留各自错误通道。
 */
public final class MetadataFailure extends RuntimeException {
    public enum Reason {GRAPH_NOT_FOUND, VERSION_NOT_FOUND, VERSION_CONFLICT, STORE_BUSY, STORE_UNAVAILABLE, STORE_FROZEN}

    private final Reason reason;

    public MetadataFailure(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
