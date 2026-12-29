package org.ontograph.metadata;

import java.io.IOException;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;

/** 物理表三段独立校验。任何执行路径都不能根据连接推断来源。 */
public record SourceRef(String catalog, String database, String table) {
    public static final String CAPABILITY = "qualified-source-v1";
    public static final String INTERNAL = "internal";

    public SourceRef {
        validateLocation(catalog, database, "source");
        Schema.ident(table);
    }

    public static void validateLocation(String catalog, String database, String path) {
        if (catalog == null || database == null)
            throw new MissingLocation(path);
        Schema.validateIdentifier(catalog, path + ".catalog");
        Schema.validateIdentifier(database, path + ".database");
    }

    /** 尚未选表的草稿可以留空，选择表后须一次提供完整位置。 */
    public static void validateDraft(String catalog, String database, String table, String path) {
        if (catalog == null && database == null && (table == null || table.isBlank())) return;
        validateLocation(catalog, database, path);
        if (table != null && !table.isBlank()) Schema.validateIdentifier(table, path + ".table");
    }

    static final class MissingLocation extends IllegalArgumentException {
        MissingLocation(String path) {
            super(path + " 必须分别填写 catalog、database 和 table");
        }
    }

    /** 只在生成 SQL 时引用各段，绝不把拼好的路径交给单段标识符函数。 */
    public String sql() {
        return Schema.ident(catalog) + "." + Schema.ident(database) + "." + Schema.ident(table);
    }

    /** 列类型快照仍使用字符串键。单段名称禁止点号，因此三段序列化无歧义。 */
    public String key() {
        return catalog + "." + database + "." + table;
    }

    /** 未选表草稿可以不提供字段，显式 null 及非字符串一律拒绝。 */
    public static final class Segment extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING))
                throw JsonMappingException.from(parser, "来源位置必须为字符串");
            return parser.getText();
        }

        @Override
        public String getNullValue(DeserializationContext context) throws JsonMappingException {
            throw JsonMappingException.from(context, "来源位置不允许显式 null");
        }

        @Override
        public String getAbsentValue(DeserializationContext context) {
            return null;
        }
    }
}
