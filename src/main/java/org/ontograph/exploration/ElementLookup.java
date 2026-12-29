package org.ontograph.exploration;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;

/**
 * 将本图不透明顶点身份还原为原生键；身份文本仅用于传输，不参与 SQL 字符串拼接。
 */
public final class ElementLookup {
    private ElementLookup() {
    }

    private static final Pattern DECIMAL = Pattern.compile("decimal(?:v2|v3)?\\((\\d+),(\\d+)\\)");
    private static final int MAX_ID_LENGTH = 700000;

    public static final class NotFound extends RuntimeException {
        public NotFound() {
            super("节点已不存在或不属于所选标签，请重新查询");
        }
    }

    public record Target(String identity, String label, List<String> parts) {
        public Target {
            parts = List.copyOf(parts);
        }

        public Schema selected(Schema schema) {
            var vertices = new LinkedHashMap<String, Schema.Mapping>();
            vertices.put(identity, schema.vertices().get(identity));
            vertices.put(label, schema.vertices().get(label));
            return new Schema(vertices, Map.of(), label.equals(identity) ? Map.of() : Map.of(label, identity));
        }

        public Object key(Schema schema, Map<String, Map<String, String>> columns) {
            var mapping = schema.vertices().get(label);
            var values = new ArrayList<Object>();
            for (int i = 0; i < parts.size(); i++)
                values.add(nativeValue(parts.get(i), columns.get(mapping.source().key()).get(mapping.ids().get(i))));
            return values.size() == 1 ? values.getFirst() : new GraphKey.Tuple(values);
        }
    }

    public static String scope(String graph) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(graph.getBytes(StandardCharsets.UTF_8)) + "/";
    }

    /**
     * 同图、主身份标签、键宽度、UTF-8 字节边界和规范编码均在借连接前校验。
     */
    public static Target decode(String graph, Schema schema, String elementId, String selectedLabel) {
        MappingStore.validateGraph(graph);
        String prefix = scope(graph);
        if (elementId == null || elementId.length() > MAX_ID_LENGTH || !elementId.startsWith(prefix)) throw invalid();
        String raw = elementId.substring(prefix.length());
        boolean tuple = raw.startsWith("v2:");
        int start = tuple ? 3 : raw.startsWith("v:") ? 2 : -1;
        if (start < 0) throw invalid();
        int split = raw.indexOf(':', start);
        if (split < 0) throw invalid();
        String identity = raw.substring(start, split);
        var primary = schema.vertices().get(identity);
        if (primary == null || !schema.identityLabel(identity).equals(identity)) throw invalid();
        String label = selectedLabel == null ? identity : selectedLabel;
        if (!schema.vertices().containsKey(label) || !schema.identityLabel(label).equals(identity)) throw invalid();
        String encoded = raw.substring(split + 1);
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(encoded)) throw invalid();
        var parts = tuple ? tupleParts(bytes) : List.of(utf8(bytes));
        if (parts.size() != primary.ids().size() || tuple != (parts.size() > 1)) throw invalid();
        Object key = tuple ? new GraphKey.Tuple(new ArrayList<>(parts)) : parts.getFirst();
        if (!GraphValue.elementId(false, identity, key).equals(raw)) throw invalid();
        return new Target(identity, label, parts);
    }

    private static List<String> tupleParts(byte[] bytes) {
        if (bytes.length < 5 || bytes[0] != 'k' || bytes[1] != '1' || bytes[2] != ';'
                || bytes[3] < '2' || bytes[3] > '8' || bytes[4] != ';') throw invalid();
        int width = bytes[3] - '0', offset = 5;
        var parts = new ArrayList<String>();
        for (int i = 0; i < width; i++) {
            int digits = offset, length = 0;
            while (offset < bytes.length && bytes[offset] >= '0' && bytes[offset] <= '9') {
                if (offset - digits >= 6) throw invalid();
                length = length * 10 + bytes[offset++] - '0';
            }
            if (digits == offset || offset >= bytes.length || bytes[offset++] != ':'
                    || length > bytes.length - offset || offset - digits > 2 && bytes[digits] == '0') throw invalid();
            parts.add(utf8(Arrays.copyOfRange(bytes, offset, offset + length)));
            offset += length;
        }
        if (offset != bytes.length) throw invalid();
        return parts;
    }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw invalid();
        }
    }

    /**
     * 按 Doris 实际列类型绑定，拒绝溢出、舍入、指数别名和隐式字符串数值比较。
     */
    static Object nativeValue(String text, String declaredType) {
        if (declaredType == null) throw invalid();
        String type = declaredType.toLowerCase(Locale.ROOT).replace(" ", "");
        if (type.matches("char\\(\\d+\\)|varchar\\(\\d+\\)|string|text")) return text;
        if (type.matches("(tinyint|smallint|int|integer|bigint|largeint)(\\(\\d+\\))?")) {
            if (text.length() > 40 || !text.matches("0|-?[1-9][0-9]*")) throw invalid();
            var number = new BigInteger(text);
            int bits = type.startsWith("tinyint") ? 8 : type.startsWith("smallint") ? 16
                                                        : type.startsWith("bigint") ? 64 : type.startsWith("largeint") ? 128 : 32;
            if (number.bitLength() >= bits) throw invalid();
            return number;
        }
        var decimal = DECIMAL.matcher(type);
        if (decimal.matches()) {
            if (text.length() > 80 || !text.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")) throw invalid();
            try {
                var number = new BigDecimal(text);
                if (!GraphValue.sourceId(number).equals(text)
                        || number.setScale(Integer.parseInt(decimal.group(2)), RoundingMode.UNNECESSARY).precision()
                        > Integer.parseInt(decimal.group(1))) throw invalid();
                return number;
            } catch (ArithmeticException error) {
                throw invalid();
            }
        }
        throw invalid();
    }

    public static GraphValue.Vertex read(Schema schema, Target target, Map<String, Map<String, String>> columns,
                                         Query.ResultBudget budget, GraphElements.Runner runner) throws SQLException {
        Object key = target.key(schema, columns);
        var ids = new ArrayList<GraphElements.Id>();
        ids.add(new GraphElements.Id(target.identity(), key));
        if (!target.label().equals(target.identity())) ids.add(new GraphElements.Id(target.label(), key));
        // 主标签仅验证身份存在，不为子标签定位重复读取主标签全部业务属性。
        var selectedProperties = Map.of(target.label(), schema.vertices().get(target.label()).properties().keySet());
        var values = GraphElements.read(schema, false, ids, 100, selectedProperties, budget, runner);
        for (var id : ids) if (!values.containsKey(id.key())) throw new NotFound();
        return (GraphValue.Vertex) GraphElements.required(values, ids.getLast());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("顶点 elementId 与本图、身份映射或原生键类型不匹配");
    }
}
