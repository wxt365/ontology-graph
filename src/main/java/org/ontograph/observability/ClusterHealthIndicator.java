package org.ontograph.observability;

import org.ontograph.cluster.WorkAdmission;
import org.springframework.boot.actuate.health.*;
import org.springframework.stereotype.Component;

@Component("cluster")
public final class ClusterHealthIndicator implements HealthIndicator {
    private final WorkAdmission admission;

    public ClusterHealthIndicator(WorkAdmission admission) {
        this.admission = admission;
    }

    @Override
    public Health health() {
        return admission.accepting() ? Health.up().build() : Health.down().build();
    }
}
