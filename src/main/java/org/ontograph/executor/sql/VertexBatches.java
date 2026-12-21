package org.ontograph.executor.sql;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.planner.Compiler;

/**
 * 大量窄顶点的 JDBC 传输策略。只记住适合批传的图版本与无参 SQL，不保存行、参数或查询结果。
 * 每次请求都在当前连接执行一条 Doris SQL。第一次按普通计划读取，避免小结果支付额外的窗口计算成本。
 */
public final class VertexBatches {
    // 一批最多 16 行、128 个值列。限制生成的 SQL 和驱动单包宽度。
    static final int ROWS = 16;
    private static final int MAX_COLUMNS = 8;
    private static final int MIN_ROWS = 4096;
    private static final int MAX_HINTS = 64;
    private static final int MAX_SQL_CHARS = 16384;
    private static final int MAX_BATCH_BYTES = 256 * 1024;
    private record Key(String graph, long version, String sql) {}
    private final LinkedHashSet<Key> hints = new LinkedHashSet<>();

    public List<List<Object>> execute(Connection db, String graph, long version, Compiler.ReadQuery query,
            QueryCancellation cancellation, Query.ExecutionLimits limits, int maxRows) throws SQLException {
        if (!query.batchableVertices() || !(query.execution() instanceof Compiler.Plan plan)
                || maxRows < MIN_ROWS || limits.maxRowBytes() < MAX_BATCH_BYTES
                || plan.sql().length() > MAX_SQL_CHARS || !plan.parameters().isEmpty()
                || plan.sql().toLowerCase(Locale.ROOT).contains("__og_batch_"))
            return Query.execute(db, query.execution(), cancellation, limits);
        int width = plan.shape().columns().stream().mapToInt(ResultShape.Column::width).sum();
        if (width == 0 || width > MAX_COLUMNS) return Query.execute(db, plan, cancellation, limits);
        var key = new Key(graph, version, plan.sql());
        boolean packed;
        synchronized (hints) {
            packed = hints.contains(key);
        }
        var transfer = new Transfer(width, packed);
        boolean keep = false;
        try {
            var rows = Query.execute(db, plan, limits.timeoutSeconds(), cancellation, limits, transfer);
            keep = transfer.narrow && rows.size() >= MIN_ROWS && rows.size() <= maxRows;
            return rows;
        } finally {
            // 失败或列类型变化时废弃提示，不重放本次查询。
            synchronized (hints) {
                hints.remove(key);
                if (keep) hints.add(key);
                if (hints.size() > MAX_HINTS) hints.removeFirst();
            }
        }
    }

    /** 本次请求独占。即使源表变更，列数和批次大小也必须在读取时重新核对。 */
    static final class Transfer {
        private final int width;
        final boolean packed;
        private boolean narrow;

        Transfer(int width, boolean packed) {
            this.width = width;
            this.packed = packed;
        }

        String sql(String original) {
            if (!packed) return original;
            var names = new ArrayList<String>();
            for (int i = 0; i < width; i++) names.add("c" + i);
            String columns = String.join(",", names);
            var fields = new ArrayList<String>();
            // 先完成原查询（含去重、分组和探测行），再按行号定位。每个位置最多一行，
            // MAX 仅提取该位置的原生列，保留 NULL 和异构键，不能先拼成字符串再切分。
            for (int slot = 0; slot < ROWS; slot++)
                for (String column : names) fields.add("MAX(IF(slot=" + slot + "," + column + ",NULL))");
            return "WITH __og_batch_input(" + columns + ") AS (" + original + "), "
                    + "__og_batch_numbered AS (SELECT " + columns + ",ROW_NUMBER() OVER ()-1 AS pos "
                    + "FROM __og_batch_input) SELECT COUNT(*)," + String.join(",", fields)
                    + " FROM (SELECT " + columns + ",pos,MOD(pos," + ROWS + ") AS slot "
                    + "FROM __og_batch_numbered) slots GROUP BY (pos DIV " + ROWS + ")";
        }

        void inspect(ResultSetMetaData metadata) throws SQLException {
            if (metadata.getColumnCount() != (packed ? 1 + width * ROWS : width))
                throw new SQLException("Doris 顶点投影列数不一致");
            long bytes = 0;
            for (int i = 0; i < width; i++) {
                int index = (packed ? 2 : 1) + i;
                switch (metadata.getColumnType(index)) {
                    case Types.BIGINT, Types.INTEGER, Types.SMALLINT -> bytes += 21;
                    case Types.VARCHAR, Types.CHAR -> {
                        int chars = metadata.getPrecision(index);
                        if (chars < 1) return;
                        bytes += 4L * chars + 4;
                    }
                    default -> { return; }
                }
            }
            narrow = bytes * ROWS <= MAX_BATCH_BYTES;
        }

        int count(ResultSet result) throws SQLException {
            int count = result.getInt(1);
            if (count < 1 || count > ROWS) throw new SQLException("Doris 顶点批次行数不合法");
            return count;
        }
    }
}
