package org.ontograph.analysis;

import java.io.IOException;
import java.sql.SQLException;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.service.GraphService;

/** REST查询/Bolt的异步管理过程与资源接口共享同一个作业服务；不作为自动刷新查询资产。 */
@Component
public final class AnalysisProcedures {
    private static final Set<String> NAMES = Set.of("wccsubmit", "wccstatus", "wcccancel", "wccresults");
    private final AnalysisJobs jobs;
    private final ObjectMapper json;
    public AnalysisProcedures(AnalysisJobs jobs, ObjectMapper json) { this.jobs = jobs; this.json = Schema.strictMapper(json); }

    public static boolean matches(String cypher) {
        var call = CypherSyntax.procedure(cypher);
        return call != null && "algo".equalsIgnoreCase(call.namespace.getText())
                && NAMES.contains(call.procedure.getText().toLowerCase(Locale.ROOT));
    }

    public GraphService.Result execute(GraphService.PublishedSchema published, String cypher, Map<String, Object> arguments,
                                        QueryCancellation cancellation, String subject) throws SQLException {
        cancellation.check();
        var call = CypherSyntax.procedure(cypher);
        String operation = call.procedure.getText().toLowerCase(Locale.ROOT);
        String name = call.argument.getText().substring(1);
        if (arguments == null || arguments.size() != 1 || !(arguments.get(name) instanceof Map<?, ?> options))
            throw new IllegalArgumentException("WCC管理过程必须且仅提供一个同名options对象");
        var allowed = new HashSet<>(Set.of("ownerNode", "jobId"));
        if (operation.equals("wccsubmit")) allowed.add("projection");
        if (operation.equals("wccresults")) allowed.addAll(Set.of("after", "limit"));
        for (var field : options.entrySet())
            if (!(field.getKey() instanceof String key) || !allowed.contains(key) || field.getValue() == null)
                throw new IllegalArgumentException("WCC管理参数含未知字段或null");
        String owner = text(options.get("ownerNode")), id = text(options.get("jobId"));
        try {
            Object value = switch (operation) {
                case "wccsubmit" -> jobs.submit(published.graph(), owner, id, subject, projection(options.get("projection")));
                case "wccstatus" -> jobs.status(published.graph(), owner, id, subject);
                case "wcccancel" -> jobs.cancel(published.graph(), owner, id, subject);
                case "wccresults" -> jobs.page(published.graph(), owner, id, subject,
                        options.containsKey("after") ? text(options.get("after")) : null,
                        options.containsKey("limit") ? integer(options.get("limit")) : 100);
                default -> throw new IllegalArgumentException("未知WCC管理过程");
            };
            cancellation.check();
            // 管理过程仅返回一页/一条收据；状态变更后的响应丢失不撤销已接受作业。
            var map = json.convertValue(value, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            return new GraphService.Result(published.version(), List.of(operation.equals("wccresults") ? "page" : "job"),
                    List.of(List.of(map)), false);
        } catch (IOException error) { throw new SQLException("WCC作业持久状态不可读取", error); }
    }

    private WccProjection projection(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("缺少完整projection对象");
        return json.convertValue(value, WccProjection.class);
    }
    private static String text(Object value) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("WCC管理参数必须为非空文本");
        return text;
    }
    private static int integer(Object value) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger))
            throw new IllegalArgumentException("limit须为1..1000整数");
        try { return new java.math.BigInteger(value.toString()).intValueExact(); }
        catch (ArithmeticException error) { throw new IllegalArgumentException("limit超出范围"); }
    }
}
