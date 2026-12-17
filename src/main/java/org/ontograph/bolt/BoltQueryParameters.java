package org.ontograph.bolt;

import java.util.*;

import org.neo4j.values.AnyValue;
import org.neo4j.values.storable.BooleanValue;
import org.neo4j.values.storable.NumberValue;
import org.neo4j.values.storable.TextValue;
import org.neo4j.values.virtual.ListValue;
import org.neo4j.values.virtual.MapValue;

/** 有界复制Bolt参数；允许过程options结构，具体语句仍由各自校验器决定合法类型。 */
final class BoltQueryParameters {
    /** 足以容纳options/sources/标签结构，不能用递归映射消耗无界栈或对象。 */
    private static final int MAX_DEPTH = 6;
    private static final int MAX_ITEMS = 16384;
    private static final int MAX_COLLECTION_SIZE = 4096;
    /** 独立于网络消息大小的解码估算负载保护，含键名及容器条目，不是JVM堆上限。 */
    private static final long MAX_BYTES = 1024L * 1024;
    private int items;
    private long bytes;

    private BoltQueryParameters() {
    }

    static Map<String, Object> decode(MapValue parameters) {
        return new BoltQueryParameters().map(parameters, 0);
    }

    private Map<String, Object> map(MapValue value, int depth) {
        check(depth, value.size());
        var result = new LinkedHashMap<String, Object>();
        value.foreach((name, item) -> {
            text(name);
            result.put(name, value(item, depth + 1));
        });
        return Collections.unmodifiableMap(result);
    }

    private Object value(AnyValue value, int depth) {
        if (++items > MAX_ITEMS) throw invalid();
        if (depth > MAX_DEPTH) throw invalid();
        if (value instanceof MapValue map) return map(map, depth);
        if (value instanceof ListValue list) {
            check(depth, list.intSize());
            var result = new ArrayList<Object>();
            for (var item : list) result.add(value(item, depth + 1));
            return List.copyOf(result);
        }
        if (value instanceof TextValue scalar) {
            String result = scalar.stringValue();
            text(result);
            return result;
        }
        if (value instanceof NumberValue scalar) {
            add(16);
            return scalar.asObjectCopy();
        }
        if (value instanceof BooleanValue scalar) {
            add(16);
            return scalar.asObjectCopy();
        }
        // 不对数组等未知Value调用asObjectCopy，避免校验前复制大型负载。
        throw new IllegalArgumentException("查询参数只接受标量、一维列表或固定过程options对象");
    }

    private void check(int depth, int size) {
        if (depth > MAX_DEPTH || size > MAX_COLLECTION_SIZE || size > MAX_ITEMS - items) throw invalid();
        add(16L + 8L * size);
    }

    private void text(String text) {
        // UTF-16估算在分配副本前检查；网络解码仍有独立的字节上限。
        add(2L * text.length() + 8);
    }

    private void add(long size) {
        bytes += size;
        if (bytes > MAX_BYTES) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Bolt参数嵌套、元素数或解码负载超过保护上限");
    }
}
