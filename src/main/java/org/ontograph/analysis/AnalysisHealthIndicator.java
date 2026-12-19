package org.ontograph.analysis;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** 只报告作业存储/生命周期是否正常，不把一个业务作业失败当成整个Doris故障。 */
@Component("analysisHealthIndicator")
public final class AnalysisHealthIndicator implements HealthIndicator {
    private final AnalysisJobs jobs;
    public AnalysisHealthIndicator(AnalysisJobs jobs) { this.jobs = jobs; }
    @Override public Health health() { return jobs.healthy() ? Health.up().build() : Health.down().build(); }
}
