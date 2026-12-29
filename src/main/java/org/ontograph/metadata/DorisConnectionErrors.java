package org.ontograph.metadata;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import com.zaxxer.hikari.SQLExceptionOverride;

/**
 * Doris 4 的权限拒绝、列不存在等语句错误也使用 HY000/1105。
 * Hikari 默认会丢弃该连接并记录完整源端异常。这里只保留已识别的单条语句错误，
 * 其余故障仍交给池处理，调用者照常收到 SQLException 并按接口合同脱敏。
 */
public final class DorisConnectionErrors implements SQLExceptionOverride {
    @java.lang.Override
    public Override adjudicate(SQLException error) {
        if (error.getErrorCode() == 1105 && "HY000".equals(error.getSQLState())
                && error.getNextException() == null && !(error instanceof SQLTimeoutException)
                && (SourceFailure.denied(error) || SourceAccess.schemaError(error))) {
            return Override.DO_NOT_EVICT;
        }
        return Override.CONTINUE_EVICT;
    }
}
