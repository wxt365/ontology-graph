package org.ontograph.bolt;

import org.neo4j.kernel.api.exceptions.Status;

/**
 * 将适配层的失败转换为官方状态机能够识别的稳定错误码。
 */
final class BoltFailure extends RuntimeException implements Status.HasStatus {
    private final Status status;

    BoltFailure(Status status, String message) {
        super(message);
        this.status = status;
    }

    BoltFailure(Status status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    @Override
    public Status status() {
        return status;
    }

    static BoltFailure unsupported(String message) {
        return new BoltFailure(Status.Statement.UnsupportedOperationError, message);
    }
}
