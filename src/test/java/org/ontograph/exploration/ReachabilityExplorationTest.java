package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.ontograph.ReachabilityFixture;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ReachabilitySql;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.ReachabilityProcedure;

import static org.junit.jupiter.api.Assertions.*;

class ReachabilityExplorationTest {
    private static final Query.ExecutionLimits BYTES = Query.ExecutionLimits.DEFAULT;

    @Test
    void read_allFixtureCases_matchIndependentOracleAcrossBatchAndReturnOrder() throws Exception {
        var fixture = new ReachabilityFixture();
        for (var test : fixture.document.get("cases")) {
            assertEquals(fixture.expected(test), fixture.oracle(test), test.get("id").asText());
            for (int batch : List.of(1, 2, 512)) {
                for (int shuffle = 0; shuffle < 10; shuffle++) {
                    var options = fixture.options(test);
                    var types = new ArrayList<>(options.relationshipTypes());
                    var sources = new ArrayList<>(options.sources());
                    Collections.shuffle(types, new Random(shuffle));
                    Collections.shuffle(sources, new Random(shuffle));
                    options = new ReachabilityProcedure.Options(1, sources, options.direction(), types, options.maxHops());
                    var request = ReachabilityExploration.prepare("impact", fixture.schema, options);
                    var actual = ReachabilityExploration.read(request, fixture.columns(), fixture.runner(new Random(shuffle)),
                            new QueryCancellation(), new ReachabilityLimits(128, 100000, 100000, batch, 5000), 100000, BYTES,
                            System.nanoTime() + 5_000_000_000L);
                    assertEquals(fixture.expected(test), actual, test.get("id") + " batch=" + batch + " shuffle=" + shuffle);
                }
            }
        }
    }

    @Test
    void integerRelation_projectionFallbackCancellationAndBidirectionalPairs() throws Exception {
        var vertex = GraphFixtures.mapping("people", "id", null, null, null, null, Map.of());
        var edge = GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of());
        var schema = new org.ontograph.metadata.Schema(Map.of("P", vertex), Map.of("R", edge));
        var columns = Map.of("internal.graph_demo.people", Map.of("id", "bigint"), "internal.graph_demo.links", Map.of("src", "bigint", "dst", "bigint"));
        String id = ElementLookup.scope("impact") + GraphValue.elementId(false, "P", 1);
        var limits = new ReachabilityLimits(128, 100, 3, 1, 5000);
        for (boolean fallback : List.of(true, false)) {
            var calls = new AtomicInteger();
            var options = new ReachabilityProcedure.Options(1, List.of(new ReachabilityProcedure.Source(id, "P")),
                    ReachabilityProcedure.Direction.OUT, List.of("R"), 64);
            var request = ReachabilityExploration.prepare("impact", schema, options);
            var result = ReachabilityExploration.read(request, columns, plan -> {
                calls.incrementAndGet();
                if (plan.sql().contains("FROM `internal`.`graph_demo`.`people` v")) return List.of(List.of(1L));
                if (plan.parameters().isEmpty())
                    return fallback ? List.of(List.of(1, 2), List.of(2, 3), List.of(4, 5), List.of(5, 6))
                            : List.of(List.of(2, 3), List.of(1, 2));
                int number = ((Number) plan.parameters().getFirst()).intValue();
                return number == 3 ? List.of() : List.of(List.of(number, number + 1));
            }, new QueryCancellation(), limits, 100, BYTES, Long.MAX_VALUE);
            assertEquals(List.of(0L, 1L, 2L), result.stream().map(row -> row.get(1)).toList());
            assertEquals(fallback ? 5 : 2, calls.get());
            var cancelled = new QueryCancellation();
            assertThrows(QueryCancellation.Cancelled.class, () -> ReachabilityExploration.read(request, columns, plan -> {
                if (!plan.parameters().isEmpty()) return List.of(List.of(1L));
                cancelled.cancel();
                return List.of(List.of(1, 2));
            }, cancelled, limits, 100, BYTES, Long.MAX_VALUE));
        }
        var options = new ReachabilityProcedure.Options(1, List.of(new ReachabilityProcedure.Source(id, "P")),
                ReachabilityProcedure.Direction.BOTH, List.of("R"), 1);
        var result = ReachabilityExploration.read(ReachabilityExploration.prepare("impact", schema, options), columns, plan -> {
            if (plan.sql().contains("FROM `internal`.`graph_demo`.`people` v")) return List.of(List.of(1L));
            assertTrue(plan.sql().contains(" OR "));
            return List.of(List.of(2, 1), List.of(1, 3), List.of(1, 1));
        }, new QueryCancellation(), limits, 100, BYTES, Long.MAX_VALUE);
        assertEquals(3, result.size());
    }

    @Test
    void read_missingDuplicateAndInvalidSource_rejectsEntireRequest() throws Exception {
        var fixture = new ReachabilityFixture();
        var options = fixture.options(fixture.document.get("cases").get(2));
        var request = ReachabilityExploration.prepare("impact", fixture.schema, options);
        assertThrows(ElementLookup.NotFound.class, () -> ReachabilityExploration.read(request, fixture.columns(), plan -> List.of(),
                new QueryCancellation(), ReachabilityLimits.DEFAULT, 100000, BYTES, System.nanoTime() + 5_000_000_000L));
        assertThrows(SQLException.class, () -> ReachabilityExploration.read(request, fixture.columns(),
                plan -> List.of(List.of("A"), List.of("A")), new QueryCancellation(), ReachabilityLimits.DEFAULT, 100000,
                BYTES, System.nanoTime() + 5_000_000_000L));
        var invalid = new ReachabilityProcedure.Options(1,
                List.of(new ReachabilityProcedure.Source(fixture.id("s1").replace("v:Supplier", "v:Project"), "Supplier")),
                options.direction(), options.relationshipTypes(), 0);
        assertThrows(IllegalArgumentException.class, () -> ReachabilityExploration.prepare("impact", fixture.schema, invalid));
    }

    @Test
    void read_aliasSources_verifyEachMembershipBeforeDeduplicationAndBindCompositeLargeInt() throws Exception {
        var schema = new PathExplorationTest().schema();
        var key = new GraphKey.Tuple(List.of("图:;", "170141183460469231731687303715884105727"));
        String id = ElementLookup.scope("impact") + GraphValue.elementId(false, "P", key);
        var options = new ReachabilityProcedure.Options(1, List.of(new ReachabilityProcedure.Source(id, "P"),
                new ReachabilityProcedure.Source(id, "C")), ReachabilityProcedure.Direction.OUT, List.of("R"), 0);
        var request = ReachabilityExploration.prepare("impact", schema, options);
        var columns = Map.of("internal.graph_demo.people", Map.of("site", "varchar(32)", "id", "largeint"),
                "internal.graph_demo.members", Map.of("site", "varchar(32)", "id", "largeint"));
        var calls = new AtomicInteger();
        var actual = ReachabilityExploration.read(request, columns, plan -> {
            calls.incrementAndGet();
            assertEquals(List.of("图:;", new BigInteger("170141183460469231731687303715884105727")), plan.parameters());
            assertFalse(plan.sql().contains("图"));
            return List.of(List.of(key));
        }, new QueryCancellation(), ReachabilityLimits.DEFAULT, 100000, BYTES, System.nanoTime() + 5_000_000_000L);
        assertEquals(2, calls.get());
        assertEquals(List.of(List.of(id, 0L, id)), actual);
        assertThrows(ElementLookup.NotFound.class, () -> ReachabilityExploration.read(request, columns,
                plan -> plan.sql().contains("FROM `internal`.`graph_demo`.`members`") ? List.of() : List.of(List.of(key)),
                new QueryCancellation(), ReachabilityLimits.DEFAULT, 100000, BYTES, System.nanoTime() + 5_000_000_000L));
        var relation = new VariablePath.Expansion("C", "P", new VariablePath.Relation("R", List.of(), true), false, false);
        var plan = ReachabilitySql.neighbors(schema, relation, List.of(key), 10);
        assertEquals(List.of("图:;", "170141183460469231731687303715884105727"), plan.parameters());
        assertTrue(plan.sql().contains("EXISTS (SELECT 1 FROM `internal`.`graph_demo`.`members` s"));
        assertTrue(plan.sql().contains("EXISTS (SELECT 1 FROM `internal`.`graph_demo`.`people` sp"));
        assertFalse(plan.sql().contains("MIN("));
        assertFalse(plan.sql().contains("CAST("));
        assertEquals(List.of(key, key), plan.shape().read(List.of("图:;", key.values().get(1), "图:;", key.values().get(1))));
    }

    @Test
    void read_limitsAcrossLayersBatchesAndTypes_failWithoutReturningPrefix() throws Exception {
        var fixture = new ReachabilityFixture();
        var request = ReachabilityExploration.prepare("impact", fixture.schema, fixture.options(fixture.document.get("cases").get(0)));
        for (var limits : List.of(new ReachabilityLimits(128, 2, 100000, 1, 5000), new ReachabilityLimits(128, 100000, 1, 1, 5000)))
            assertThrows(Query.TraversalLimit.class, () -> ReachabilityExploration.read(request, fixture.columns(), fixture.runner(new Random(1)),
                    new QueryCancellation(), limits, 100000, BYTES, System.nanoTime() + 5_000_000_000L));
        assertThrows(Query.ResultLimit.class, () -> ReachabilityExploration.read(request, fixture.columns(), fixture.runner(new Random(1)),
                new QueryCancellation(), ReachabilityLimits.DEFAULT, 2, BYTES, System.nanoTime() + 5_000_000_000L));
        assertThrows(Query.ResultLimit.class, () -> ReachabilityExploration.read(request, fixture.columns(), fixture.runner(new Random(1)),
                new QueryCancellation(), ReachabilityLimits.DEFAULT, 100000, new Query.ExecutionLimits(30, 32, 64),
                System.nanoTime() + 5_000_000_000L));
    }

    @Test
    void read_cancelAndExpiredDeadline_preventNextSqlAndDoNotResetPerBatch() throws Exception {
        var fixture = new ReachabilityFixture();
        var request = ReachabilityExploration.prepare("impact", fixture.schema, fixture.options(fixture.document.get("cases").get(0)));
        var cancellation = new QueryCancellation();
        var calls = new AtomicInteger();
        assertThrows(QueryCancellation.Cancelled.class, () -> ReachabilityExploration.read(request, fixture.columns(), plan -> {
            calls.incrementAndGet(); cancellation.cancel(); return List.of(List.of("A"), List.of("B"));
        }, cancellation, ReachabilityLimits.DEFAULT, 100000, BYTES, System.nanoTime() + 5_000_000_000L));
        assertEquals(1, calls.get());
        assertThrows(Query.ExecutionTimeout.class, () -> ReachabilityExploration.read(request, fixture.columns(), plan -> {
            fail("总期限到达后不得执行SQL"); return List.of();
        }, new QueryCancellation(), ReachabilityLimits.DEFAULT, 100000, BYTES, System.nanoTime() - 1));
    }
}
