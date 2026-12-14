package org.ontograph.api.vo.response;

import java.util.List;

import org.ontograph.quality.DataQuality;

/**
 * complete=false 时 valid=null；未完成项保留在 checks 中，不将部分检查伪装成通过。
 */
public record QualityCheckResponse(long version, boolean complete, Boolean valid, int plannedChecks,
                                   int completedChecks,
                                   long elapsedMs, List<DataQuality.Check> checks) {
    public QualityCheckResponse {
        checks = List.copyOf(checks);
    }

    public static QualityCheckResponse from(long version, DataQuality.Report report) {
        return new QualityCheckResponse(version, report.complete(), report.valid(), report.plannedChecks(), report.completedChecks(),
                report.elapsedMs(), report.checks());
    }
}
