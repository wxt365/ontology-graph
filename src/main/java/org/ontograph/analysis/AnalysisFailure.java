package org.ontograph.analysis;

/** 固定错误类别，不把源端SQL、凭据或任意异常正文写入持久作业。 */
public final class AnalysisFailure extends RuntimeException {
    private final int status;
    private final AnalysisJob.Failure detail;

    public AnalysisFailure(int status, String code, String message) {
        this(status, new AnalysisJob.Failure(code, null, null, null), message);
    }

    public AnalysisFailure(int status, AnalysisJob.Failure detail, String message) {
        super(message);
        this.status = status;
        this.detail = detail;
    }

    public int status() { return status; }
    public AnalysisJob.Failure detail() { return detail; }

    public static void limit(String constraint, long maximum, long observed) {
        if (observed > maximum) throw new AnalysisFailure(422,
                new AnalysisJob.Failure("ANALYSIS_LIMIT", constraint, maximum, observed),
                "图分析超过" + constraint + "预算，请缩小投影或调整实例配置");
    }
}
