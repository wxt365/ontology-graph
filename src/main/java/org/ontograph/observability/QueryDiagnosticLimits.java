package org.ontograph.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** 每次查询最多保留的层明细；超出的层仍执行、仍累计指标，仅不保留逐层记录。 */
@ConfigurationProperties(value = "graph.diagnostics", ignoreUnknownFields = false)
public record QueryDiagnosticLimits(@DefaultValue("128") int maxDetailLayers,
                                    @DefaultValue("128") int maxDetailStatements,
                                    @DefaultValue("false") boolean sqlCorrelationEnabled) {
    public static final QueryDiagnosticLimits DEFAULT = new QueryDiagnosticLimits(128, 128, false);

    public QueryDiagnosticLimits(int maxDetailLayers) {
        this(maxDetailLayers, 128, false);
    }

    public QueryDiagnosticLimits(int maxDetailLayers, int maxDetailStatements) {
        this(maxDetailLayers, maxDetailStatements, false);
    }

    @ConstructorBinding
    public QueryDiagnosticLimits {
        if (maxDetailLayers < 0) {
            throw new IllegalArgumentException("graph.diagnostics.max-detail-layers必须为非负整数，0不保留逐层明细");
        }
        if (maxDetailStatements < 0) {
            throw new IllegalArgumentException("graph.diagnostics.max-detail-statements必须为非负整数，0不保留逐条语句明细");
        }
    }
}
