package org.ontograph.executor.frontier;

import org.ontograph.GraphFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.ontograph.GraphServerTest;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

/** 复用现有Doris，在随机库中核对空关系预算及真实空聚合结果，不启动数据库。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class FrontierFinalBudgetDorisTest {
    private record Fixture(String cypher, Schema schema, long cells, long count) {}

    @Test
    void execute_emptyAndSharedRelations_enforceExactBudgetAndPreserveDorisCounts() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var schema = GraphFixtures.load(Path.of("examples/modern/schema.json"));
            String zero = "MATCH p=(a:person {name:'marko'})-[r:knows*0]->(b:person) ";
            var fixtures = List.of(
                    new Fixture(zero + "RETURN count(*)", schema, 7, 1),
                    new Fixture(zero.replace("marko", "absent") + "RETURN count(*)", schema, 7, 0),
                    new Fixture(zero + "WHERE ALL(e IN r WHERE true) RETURN count(*)", schema, 11, 1),
                    new Fixture(zero.replace("marko", "absent")
                            + "WHERE ALL(e IN r WHERE true) RETURN count(*)", schema, 11, 0),
                    new Fixture(zero + "WHERE ALL(e IN r WHERE true) AND NONE(e IN r WHERE false) RETURN count(*)",
                            schema, 11, 1),
                    new Fixture("MATCH p=(a:person {name:'marko'}) "
                            + "WHERE ALL(e IN relationships(p) WHERE true) RETURN count(*)",
                            new Schema(schema.vertices(), Map.of()), 7, 1));
            for (var fixture : fixtures) {
                var plan = (VariablePath) Compiler.compile(fixture.schema, fixture.cypher, Map.of(), 100).execution();
                // 精确边界必须真实执行成功，少一格必须失败；不能直接返回空数组代替COUNT=0。
                var exact = limits(fixture.cells);
                assertEquals(List.of(List.of(fixture.count)),
                        plan.execute(setup.getConnection(), new QueryCancellation(), exact), fixture.cypher);
                var error = assertThrows(Query.TraversalLimit.class,
                        () -> plan.execute(setup.getConnection(), new QueryCancellation(), limits(fixture.cells - 1)),
                        fixture.cypher);
                assertEquals("最终候选及列表单元格", error.limit().constraint());
                assertEquals(fixture.cells - 1, error.limit().maximum());
            }
        });
    }

    private static Query.ExecutionLimits limits(long cells) {
        return new Query.ExecutionLimits(30, Query.MAX_ROW_BYTES, Query.MAX_RESULT_BYTES, 32768, cells);
    }
}
