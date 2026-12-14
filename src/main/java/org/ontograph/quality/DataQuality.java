package org.ontograph.quality;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/**
 * 显式读取源数据的质量诊断；不修改 Doris 或映射，不参与每次发布的隐式全表扫描。
 */
public final class DataQuality {
    private static final Logger LOG = LoggerFactory.getLogger(DataQuality.class);

    private DataQuality() {
    }

    public enum Rule {NULL_ID, DUPLICATE_ID, DANGLING_SOURCE, DANGLING_TARGET, IDENTITY_SUBSET}

    public enum Target {VERTEX, EDGE}

    public enum Unit {ROWS, IDS}

    public enum Status {PASSED, FAILED, TIMED_OUT, ERROR, NOT_RUN}

    /**
     * null 标签列表选择全部，空列表选择零个标签；省略规则时检查全部适用规则。
     */
    public record Options(List<String> vertices, List<String> edges, List<Rule> checks,
                          int timeoutMs, int maxExamples, int maxChecks) {
        public Options {
            vertices = labels(vertices);
            edges = labels(edges);
            if (checks != null) {
                if (checks.isEmpty() || checks.size() > Rule.values().length || checks.stream().anyMatch(Objects::isNull))
                    throw new IllegalArgumentException("checks 必须包含 1～5 个有效规则");
                checks = List.copyOf(new LinkedHashSet<>(checks));
            }
            if (timeoutMs < 100 || timeoutMs > 60000 || maxExamples < 0 || maxExamples > 20 || maxChecks < 1 || maxChecks > 512)
                throw new IllegalArgumentException("质量检查预算不合法：timeoutMs 100～60000、maxExamples 0～20、maxChecks 1～512");
        }

        private static List<String> labels(List<String> labels) {
            if (labels == null) return null;
            if (labels.size() > 256) throw new IllegalArgumentException("质量检查的顶点或边标签列表最多 256 项");
            for (String label : labels)
                if (label == null || !label.matches("[A-Za-z_][A-Za-z_0-9]*"))
                    throw new IllegalArgumentException("质量检查标签必须是合法的非空标识符");
            return List.copyOf(new LinkedHashSet<>(labels));
        }
    }

    /**
     * violations 为完整 SQL 计数；未完成检查必须为 null，不能用零伪装成通过。
     */
    public record Check(Target target, String label, Rule rule, Status status, Long violations, Unit unit,
                        List<Map<String, Object>> examples, boolean examplesTruncated, String errorCode) {
        public Check {
            examples = List.copyOf(examples);
        }
    }

    public record Report(boolean complete, Boolean valid, int plannedChecks, int completedChecks,
                         long elapsedMs, List<Check> checks) {
        public Report {
            checks = List.copyOf(checks);
        }
    }

    public record CheckPlan(Target target, String label, Rule rule, Unit unit, List<String> columns,
                            Compiler.Plan query) {
    }

    public record Plan(Options options, List<CheckPlan> checks) {
        public Plan {
            checks = List.copyOf(checks);
        }

        public Report execute(Connection db, QueryCancellation cancellation, long started) throws SQLException {
            long deadline = started + TimeUnit.MILLISECONDS.toNanos(options.timeoutMs);
            var results = new ArrayList<Check>();
            var responseBudget = new Query.ResultBudget();
            String stopped = null;
            for (var check : checks) {
                cancellation.check();
                responseBudget.addRow(List.of(check.target, check.label, check.rule, check.unit));
                if (stopped == null && deadline - System.nanoTime() <= 0) stopped = "TIME_BUDGET_EXHAUSTED";
                if (stopped != null) {
                    results.add(incomplete(check, Status.NOT_RUN, stopped));
                    continue;
                }
                try {
                    long remaining = deadline - System.nanoTime();
                    int seconds = (int) Math.max(1, TimeUnit.NANOSECONDS.toSeconds(Math.max(0, remaining - 1)) + 1);
                    var rows = Query.execute(db, check.query, seconds, cancellation);
                    if (deadline - System.nanoTime() <= 0) throw new SQLTimeoutException("质量检查总预算已耗尽");
                    if (rows.isEmpty()) throw new SQLException("质量计数没有返回结果");
                    long count = count(rows.getFirst().getFirst());
                    var examples = new ArrayList<Map<String, Object>>();
                    int present = 0;
                    for (var row : rows) {
                        if (count(row.getFirst()) != count) throw new SQLException("质量计数结果不一致");
                        // LEFT JOIN 的空行没有样例，但 NULL_ID 的实际样例可以包含空 ID。
                        if (options.maxExamples == 0 || row.get(1) == null) continue;
                        present++;
                        if (examples.size() >= options.maxExamples) continue;
                        var example = new LinkedHashMap<String, Object>();
                        for (int i = 0; i < check.columns.size(); i++) {
                            String column = check.columns.get(i);
                            Object value = row.get(i + 2);
                            example.put(column, column.equals("occurrences") ? count(value) : diagnosticId(value));
                        }
                        responseBudget.addRow(List.of(example));
                        examples.add(Collections.unmodifiableMap(example));
                    }
                    if (options.maxExamples > 0 && (count > 0 && present == 0 || present > count))
                        throw new SQLException("质量计数与样例结果不一致");
                    boolean truncated = count > 0 && (options.maxExamples == 0 || present > options.maxExamples);
                    results.add(new Check(check.target, check.label, check.rule, count == 0 ? Status.PASSED : Status.FAILED,
                            count, check.unit, examples, truncated, null));
                } catch (SQLException error) {
                    if (cancellation.isCancelled()) {
                        cancellation.check();
                        throw error;
                    }
                    boolean timeout = error instanceof SQLTimeoutException || "57014".equals(error.getSQLState()) || error.getErrorCode() == 3024;
                    stopped = timeout ? "TIME_BUDGET_EXHAUSTED" : "PREVIOUS_CHECK_ERROR";
                    results.add(incomplete(check, timeout ? Status.TIMED_OUT : Status.ERROR, timeout ? "QUERY_TIMEOUT" : "DORIS_ERROR"));
                    LOG.warn("数据质量检查未完成 target={} label={} rule={} SQLState={} code={}",
                            check.target, check.label, check.rule, error.getSQLState(), error.getErrorCode());
                }
            }
            cancellation.check();
            int completed = (int) results.stream().filter(check -> check.status == Status.PASSED || check.status == Status.FAILED).count();
            boolean complete = completed == checks.size();
            Boolean valid = complete ? results.stream().noneMatch(check -> check.status == Status.FAILED) : null;
            return new Report(complete, valid, checks.size(), completed,
                    TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - started)), results);
        }
    }

    /**
     * 全部规则及范围在借连接前校验，计划超出 maxChecks 时拒绝，不能静默丢弃尾部规则。
     */
    public static Plan plan(Schema schema, Options options) {
        Schema.validate(schema);
        if (options == null) throw new IllegalArgumentException("质量检查选项不能为空");
        var rules = options.checks == null ? EnumSet.allOf(Rule.class) : EnumSet.copyOf(options.checks);
        var vertices = select(options.vertices, schema.vertices(), "顶点");
        var edges = select(options.edges, schema.edges(), "边");
        var plans = new ArrayList<CheckPlan>();
        String bad = "__ontograph_quality_rows";
        var tables = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        schema.vertices().values().forEach(mapping -> tables.add(mapping.table()));
        schema.edges().values().forEach(mapping -> tables.add(mapping.table()));
        while (tables.contains(bad)) bad += "_";
        for (String label : vertices) {
            var vertex = schema.vertices().get(label);
            var ids = KeySql.columns("", vertex.ids());
            var fields = List.of(new SampleField("id", ids));
            if (rules.contains(Rule.NULL_ID)) add(plans, options, Target.VERTEX, label, Rule.NULL_ID, Unit.ROWS,
                    fields, "SELECT " + sampleProjection(fields) + " FROM " + ident(vertex.table())
                            + " WHERE " + KeySql.missing(ids), bad);
            if (rules.contains(Rule.DUPLICATE_ID)) duplicates(plans, options, Target.VERTEX, label, vertex, bad);
            if (rules.contains(Rule.IDENTITY_SUBSET) && schema.identityLabels().containsKey(label)) {
                var parent = schema.vertices().get(schema.identityLabel(label));
                var keys = KeySql.columns("s", vertex.ids());
                var subsetFields = List.of(new SampleField("id", keys));
                add(plans, options, Target.VERTEX, label, Rule.IDENTITY_SUBSET, Unit.ROWS, subsetFields,
                        "SELECT " + sampleProjection(subsetFields) + " FROM " + ident(vertex.table()) + " s LEFT ANTI JOIN "
                                + ident(parent.table()) + " p ON " + KeySql.equal(keys, KeySql.columns("p", parent.ids()))
                                + " WHERE " + KeySql.present(keys), bad);
            }
        }
        for (String label : edges) {
            var edge = schema.edges().get(label);
            var fields = List.of(new SampleField("id", KeySql.columns("e", edge.ids())),
                    new SampleField("source", KeySql.columns("e", edge.sources())),
                    new SampleField("target", KeySql.columns("e", edge.targets())));
            String projection = "SELECT " + sampleProjection(fields) + " FROM ";
            if (rules.contains(Rule.NULL_ID)) add(plans, options, Target.EDGE, label, Rule.NULL_ID, Unit.ROWS,
                    fields, projection + ident(edge.table()) + " e WHERE " + KeySql.missing(KeySql.columns("e", edge.ids())), bad);
            if (rules.contains(Rule.DUPLICATE_ID)) duplicates(plans, options, Target.EDGE, label, edge, bad);
            for (var rule : List.of(Rule.DANGLING_SOURCE, Rule.DANGLING_TARGET))
                if (rules.contains(rule)) {
                    var vertex = schema.vertices().get(rule == Rule.DANGLING_SOURCE ? edge.from() : edge.to());
                    var endpoint = KeySql.columns("e", rule == Rule.DANGLING_SOURCE ? edge.sources() : edge.targets());
                    add(plans, options, Target.EDGE, label, rule, Unit.ROWS, fields,
                            projection + ident(edge.table()) + " e LEFT ANTI JOIN " + ident(vertex.table())
                                    + " v ON " + KeySql.equal(endpoint, KeySql.columns("v", vertex.ids())), bad);
                }
        }
        if (plans.isEmpty()) throw new IllegalArgumentException("所选标签与规则没有适用的质量检查");
        return new Plan(options, plans);
    }

    private static List<String> select(List<String> requested, Map<String, Schema.Mapping> available, String kind) {
        if (requested == null) return List.copyOf(available.keySet());
        for (String label : requested)
            if (!available.containsKey(label)) throw new IllegalArgumentException("未定义的" + kind + "标签 " + label);
        return requested;
    }

    private static void duplicates(List<CheckPlan> plans, Options options, Target target, String label, Schema.Mapping mapping, String bad) {
        var ids = KeySql.columns("", mapping.ids());
        var fields = List.of(new SampleField("id", ids), new SampleField("occurrences", List.of("COUNT(*)")));
        add(plans, options, target, label, Rule.DUPLICATE_ID, Unit.IDS, fields,
                "SELECT " + sampleProjection(fields) + " FROM " + ident(mapping.table())
                        + " WHERE " + KeySql.present(ids) + " GROUP BY " + String.join(",", ids) + " HAVING COUNT(*) > 1", bad);
    }

    /**
     * 对外保留 id/source/target 逻辑字段，对内按键分量投影，诊断允许部分 NULL。
     */
    private record SampleField(String name, List<String> expressions) {
        List<String> aliases() {
            var result = new ArrayList<String>();
            for (int part = 0; part < expressions.size(); part++)
                result.add(KeySql.field(name, part, expressions.size()));
            return result;
        }
    }

    private static String sampleProjection(List<SampleField> fields) {
        return String.join(",", fields.stream().flatMap(field -> KeySql.projections(field.expressions, field.name).stream()).toList());
    }

    private static void add(List<CheckPlan> plans, Options options, Target target, String label, Rule rule,
                            Unit unit, List<SampleField> fields, String violations, String bad) {
        if (plans.size() >= options.maxChecks)
            throw new IllegalArgumentException("质量检查项超过 maxChecks，请缩小标签或规则范围");
        String relation = ident(bad);
        String sql = "WITH " + relation + " AS (" + violations + ") ";
        var shape = new ArrayList<ResultShape.Column>();
        if (options.maxExamples == 0) sql += "SELECT COUNT(*) FROM " + relation;
        else {
            var aliases = fields.stream().flatMap(field -> field.aliases().stream()).toList();
            sql += "SELECT totals.n,samples.example_present," + String.join(",", aliases.stream().map(column -> "samples." + ident(column)).toList())
                    + " FROM (SELECT COUNT(*) AS n FROM " + relation + ") totals LEFT JOIN (SELECT 1 AS example_present,"
                    + String.join(",", aliases.stream().map(Schema::ident).toList()) + " FROM " + relation
                    + " LIMIT " + (options.maxExamples + 1) + ") samples ON 1=1";
            shape.add(new ResultShape.Scalar());
            shape.add(new ResultShape.Scalar());
            fields.forEach(field -> shape.add(new ResultShape.DiagnosticKey(field.expressions.size())));
        }
        plans.add(new CheckPlan(target, label, rule, unit, fields.stream().map(SampleField::name).toList(),
                new Compiler.Plan(sql, List.of(), new ResultShape(shape))));
    }

    private static Check incomplete(CheckPlan check, Status status, String code) {
        return new Check(check.target, check.label, check.rule, status, null, check.unit, List.of(), false, code);
    }

    private static long count(Object value) throws SQLException {
        try {
            if (!(value instanceof Number number)) throw new NumberFormatException();
            long result = new java.math.BigDecimal(number.toString()).longValueExact();
            if (result < 0) throw new NumberFormatException();
            return result;
        } catch (ArithmeticException | NumberFormatException error) {
            throw new SQLException("Doris 返回了非法质量计数", error);
        }
    }

    private static Object diagnosticId(Object value) {
        if (value == null) return null;
        if (value instanceof List<?> parts)
            return Collections.unmodifiableList(parts.stream().map(DataQuality::diagnosticId).toList());
        if (value instanceof byte[] binary) return Base64.getEncoder().encodeToString(binary);
        if (value instanceof Number || value instanceof String) return GraphValue.sourceId(value);
        return value.toString();
    }
}
