package org.ontograph.executor.frontier;

import java.sql.SQLException;
import java.util.List;

import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ReachabilitySql;

/** 仅用于两个原生单列有符号整数键。分隔符不可能出现在十进制整数中。 */
final class IntegerPairBatch {
    private static final int MAX_PAIR_BYTES = 2 * (Long.toString(Long.MIN_VALUE).length() + 1);
    // COUNT、引号、行边界和分隔符。即使每批只有一对，也必须满足原有字节预算。
    private static final int BATCH_OVERHEAD = 16;

    private IntegerPairBatch() {}

    static boolean fits(int maximum, Query.ExecutionLimits bytes) {
        return maximum >= ReachabilitySql.PAIRS_PER_ROW
                && bytes.maxRowBytes() >= ReachabilitySql.PAIRS_PER_ROW * MAX_PAIR_BYTES + BATCH_OVERHEAD
                && bytes.maxResultBytes() >= (maximum + 1L) * (MAX_PAIR_BYTES + BATCH_OVERHEAD);
    }

    /** 每对都带结束符，配合独立 COUNT 校验，避免截断的最后一个整数被误读成另一个合法键。 */
    static void append(List<Object> batch, List<List<Object>> result, int limit, Query.ResultBudget budget)
            throws SQLException {
        if (batch.size() != 2 || !(batch.getFirst() instanceof Long count)
                || count < 1 || count > ReachabilitySql.PAIRS_PER_ROW || count > limit - result.size()
                || !(batch.getLast() instanceof String text) || text.length() > count * MAX_PAIR_BYTES)
            throw new SQLException("Doris 邻接批次类型、长度或数量不合法");
        int offset = 0;
        for (int i = 0; i < count; i++) {
            int comma = text.indexOf(',', offset);
            int end = text.indexOf(';', comma + 1);
            if (comma <= offset || end <= comma + 1)
                throw new SQLException("Doris 邻接批次不完整");
            try {
                List<Object> pair = List.of(Long.parseLong(text, offset, comma, 10),
                        Long.parseLong(text, comma + 1, end, 10));
                budget.addRow(pair);
                result.add(pair);
            } catch (NumberFormatException error) {
                throw new SQLException("Doris 邻接批次包含非法整数键");
            }
            offset = end + 1;
        }
        if (offset != text.length()) throw new SQLException("Doris 邻接批次与声明数量不一致");
    }
}
