package org.ontograph.metadata;

import java.sql.SQLException;
import java.util.Locale;

/** 来源错误只带固定对外消息，避免泄露 Doris 账号、地址及不可见对象。 */
public final class SourceFailure extends RuntimeException {
    private final int status;
    private final String code;

    private SourceFailure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }

    public static SourceFailure denied() {
        return new SourceFailure(403, "SOURCE_ACCESS_DENIED", "来源不可访问，请核对允许范围与读取权限");
    }

    public static SourceFailure unsupported() {
        return new SourceFailure(400, "UNSUPPORTED_SOURCE_SCOPE", "当前版本不支持指定来源范围");
    }

    public static SourceFailure incomplete() {
        return new SourceFailure(409, "INCOMPLETE_SOURCE_LOCATION",
                "映射缺少来源位置，请补齐每个顶点和边的 catalog、database、table 后以新图名发布");
    }

    public static SourceFailure notReady() {
        return new SourceFailure(409, "MAPPING_FORMAT_NOT_READY", "请核对多库配置、读取门槛及工作台版本");
    }

    public static SourceFailure unavailable(SQLException error) {
        if (denied(error)) return denied();
        if (error instanceof java.sql.SQLTimeoutException)
            return new SourceFailure(504, "QUERY_TIMEOUT", "Doris 来源检查超时");
        return new SourceFailure(502, "DORIS_ERROR", "Doris 来源检查失败");
    }

    /** Doris 4.x 多种拒绝共用 HY000/1105，不能将所有 1105 都认作权限错误。 */
    public static boolean denied(SQLException error) {
        for (var e = error; e != null; e = e.getNextException()) {
            if (e.getErrorCode() == 1044 || e.getErrorCode() == 1142 || e.getErrorCode() == 1143)
                return true;
            String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            if (message.contains("permission denied") || message.contains("access denied")
                    || message.contains("command denied") || message.contains("not have privilege"))
                return true;
        }
        return false;
    }
}
