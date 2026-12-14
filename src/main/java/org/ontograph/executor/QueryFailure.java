package org.ontograph.executor;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import org.ontograph.executor.sql.Query;

/** 协议无关的执行失败分类；协议层分别映射状态码，不能根据异常消息猜测超时。 */
public final class QueryFailure {
    public enum Kind { CANCELLED, INVALID, BUSY, RESULT_LIMIT, TRAVERSAL_LIMIT, TIMEOUT, DORIS_ERROR, ERROR }

    private QueryFailure() {}

    /** 取消优先于源端错误；只检查当前异常，不改变调用方的异常包装合同。 */
    public static Kind classify(Throwable error, boolean cancellationRequested) {
        if (cancellationRequested || error instanceof QueryCancellation.Cancelled) return Kind.CANCELLED;
        if (error instanceof IllegalArgumentException) return Kind.INVALID;
        if (error instanceof Query.Busy) return Kind.BUSY;
        if (error instanceof Query.ResultLimit) return Kind.RESULT_LIMIT;
        if (error instanceof Query.TraversalLimit) return Kind.TRAVERSAL_LIMIT;
        if (error instanceof SQLTimeoutException || error instanceof SQLException sql
                && ("57014".equals(sql.getSQLState()) || sql.getErrorCode() == 3024)) return Kind.TIMEOUT;
        if (error instanceof SQLException) return Kind.DORIS_ERROR;
        return Kind.ERROR;
    }
}
