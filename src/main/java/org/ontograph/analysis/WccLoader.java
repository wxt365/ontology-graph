package org.ontograph.analysis;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;

/** 一次完整有界读取后再计算；映射检查、各身份域及各关系共享总期限。 */
public final class WccLoader {
    public record Projection(WccEngine engine, String mappingDigest) {}
    private WccLoader() {}

    public static Projection load(String graph, WccProjection projection, Schema schema, Connection db,
                                  AnalysisRun run) throws SQLException {
        run.check();
        var types = new HashMap<String, Map<String, String>>();
        MappingStore.validateColumns(schema, db, types, run.deadline(), run.cancellation());
        String mappingDigest;
        try {
            var json = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            mappingDigest = WccEngine.hash(json.writeValueAsBytes(new Object[]{"wcc-mapping-v1", projection, schema, types}));
        } catch (java.io.IOException error) { throw new SQLException("无法编码WCC映射摘要", error); }
        var domains = WccSql.domains(schema, projection);
        var engine = new WccEngine(run);
        String scope = ElementLookup.scope(graph);
        for (var domain : domains.entrySet()) {
            run.check();
            AnalysisJdbc.scan(db, WccSql.vertices(schema, domain.getKey(), domain.getValue(),
                    run.limits().maxVertices() - engine.vertices()), run,
                    row -> engine.vertex(scope + GraphValue.elementId(false, domain.getKey(), row.getFirst())));
        }
        for (var entry : schema.edges().entrySet()) {
            run.check();
            var edge = entry.getValue();
            String from = schema.identityLabel(edge.from()), to = schema.identityLabel(edge.to());
            AnalysisJdbc.scan(db, WccSql.edges(schema, edge, domains, run.limits().maxEdges() - engine.edges()), run,
                    row -> engine.edge(scope + GraphValue.elementId(true, entry.getKey(), row.get(0)),
                            scope + GraphValue.elementId(false, from, row.get(1)),
                            scope + GraphValue.elementId(false, to, row.get(2))));
        }
        run.check(); return new Projection(engine, mappingDigest);
    }
}
