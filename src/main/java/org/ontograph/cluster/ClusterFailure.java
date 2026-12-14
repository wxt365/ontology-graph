package org.ontograph.cluster;

/**
 * 可恢复的路由观察错误；不可据此推断原执行已停止或尚未提交。
 */
public final class ClusterFailure extends RuntimeException {
    private final int status;
    private final String code;

    public ClusterFailure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ClusterFailure unknown() {
        return new ClusterFailure(503, "EXECUTION_OWNER_UNAVAILABLE", "原执行实例不可确认，请读取原状态；不能自动重放查询");
    }
}
