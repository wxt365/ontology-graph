package org.ontograph.workbench;

import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;

/**
 * 工作台配置与可执行 Schema 分开保存；编辑说明和布局不会进入查询映射。
 */
public final class WorkbenchDocuments {
    private WorkbenchDocuments() {
    }

    public record Document<T>(long revision, T content) {
    }

    public record PropertyInfo(String type, String description, String unit,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) List<String> enumValues,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String displayName) {
        public PropertyInfo {
            if (enumValues != null) enumValues = Collections.unmodifiableList(new ArrayList<>(enumValues));
        }

        public PropertyInfo(String type, String description, String unit) {
            this(type, description, unit, null, null);
        }

        public PropertyInfo(String type, String description, String unit, List<String> enumValues) {
            this(type, description, unit, enumValues, null);
        }
    }

    public record Appearance(String displayName, String description, String color, Double x, Double y,
                             String cardinality,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String displayProperty,
                             Map<String, PropertyInfo> properties) {
        public Appearance {
            properties = freeze(properties);
        }

        /** 保留旧文档和测试代码的构造方式，未指定画布显示属性时按默认规则展示。 */
        public Appearance(String displayName, String description, String color, Double x, Double y,
                          String cardinality, Map<String, PropertyInfo> properties) {
            this(displayName, description, color, x, y, cardinality, null, properties);
        }
    }

    public record Editor(Map<String, Appearance> vertices, Map<String, Appearance> edges) {
        public Editor {
            vertices = freeze(vertices);
            edges = freeze(edges);
        }
    }

    public record Draft(Long baseVersion, Schema schema, Editor editor,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) LogicalModel logical) {
        public Draft(Long baseVersion, Schema schema, Editor editor) {
            this(baseVersion, schema, editor, null);
        }

        /** 逻辑模型可能尚未命名，投影会跳过这类元素。核权时仍要覆盖其已绑定的物理列。 */
        public Schema accessSchema() {
            if (logical == null) return schema;
            var sources = new LinkedHashMap<String, Schema.Mapping>();
            java.util.stream.Stream.concat(logical.vertices().values().stream(), logical.edges().values().stream())
                    .forEach(element -> {
                        var columns = new LinkedHashMap<String, String>();
                        element.properties().forEach((key, property) -> columns.put(key, property.column()));
                        element.candidateKeys().forEach((key, candidate) -> {
                            if (candidate.columns() == null) return;
                            for (int i = 0; i < candidate.columns().size(); i++)
                                columns.put(key + ":" + i, candidate.columns().get(i));
                        });
                        sources.put("element" + sources.size(), new Schema.Mapping(element.table(), null,
                                null, null, null, null, columns, element.idColumns(), element.sourceColumns(),
                                element.targetColumns(), element.catalog(), element.database()));
                    });
            return new Schema(sources, Map.of());
        }

        public Draft {
            if (logical != null) {
                var projection = LogicalModel.project(logical);
                if (schema != null && !schema.equals(projection.schema()) || editor != null && !editor.equals(projection.editor()))
                    throw new IllegalArgumentException("逻辑模型与schema/editor投影不一致，请重新生成映射，不得静默丢失逻辑内容");
                schema = projection.schema();
                editor = projection.editor();
            }
        }
    }

    /**
     * 修订 ID 由草稿 revision 与完整内容计算，不随最新草稿的修改而变化。
     */
    public record ModelRevision(String id, long draftRevision, Draft content) {
    }

    public record PublicationIntent(String publicationId, String modelRevision, long draftRevision,
                                    long expectedVersion) {
        SchemaPublication publication() {
            return new SchemaPublication(publicationId, modelRevision, expectedVersion);
        }
    }

    /**
     * 参数保存为 JSON 文本，保留 LARGEINT/DECIMAL 字面量，不经浏览器 Number 二次舍入。
     */
    public record Card(String id, String title, String graph, String cypher, String parameters,
                       String view, Integer span, Integer height,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String queryId,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Long queryRevision,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Long confirmedVersion,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String confirmedBinding) {
        public Card(String id, String title, String graph, String cypher, String parameters, String view, Integer span, Integer height) {
            this(id, title, graph, cypher, parameters, view, span, height, null, null, null, null);
        }

        public boolean bound() {
            return queryId != null;
        }
    }

    public record Dashboard(String title, List<Card> cards) {
        public Dashboard {
            if (cards != null) cards = Collections.unmodifiableList(new ArrayList<>(cards));
        }
    }

    private static <K, V> Map<K, V> freeze(Map<K, V> value) {
        return value == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    private static void text(String value, int maximum, String path, boolean required) {
        require(value == null ? !required : value.length() <= maximum && (!required || !value.isBlank()), path + " 长度或内容不合法");
    }

    /**
     * 允许未填完的物理映射草稿，发布时仍必须经过 Schema.validate 和 Doris 校验。
     */
    public static void validate(Draft draft) {
        require(draft != null && draft.baseVersion != null && draft.baseVersion >= 0, "草稿必须包含非负 baseVersion");
        require(draft.schema != null && draft.schema.vertices() != null && draft.schema.edges() != null, "草稿 schema 必须包含 vertices 和 edges 对象");
        mappings(draft.schema.vertices(), "vertices");
        mappings(draft.schema.edges(), "edges");
        require(draft.schema.identityLabels().size() <= 256, "identityLabels 最多 256 项");
        draft.schema.identityLabels().forEach((label, parent) -> {
            Schema.ident(label);
            text(parent, 128, "identityLabels", false);
        });
        require(draft.editor != null && draft.editor.vertices != null && draft.editor.edges != null, "草稿必须包含 editor.vertices 和 editor.edges 对象");
        appearance(draft.editor.vertices, draft.schema.vertices(), false);
        appearance(draft.editor.edges, draft.schema.edges(), true);
    }

    private static void mappings(Map<String, Schema.Mapping> mappings, String kind) {
        require(mappings.size() <= 256, kind + " 最多 256 个标签");
        mappings.forEach((label, mapping) -> {
            Schema.ident(label);
            text(label, 128, kind + " 标签", true);
            require(mapping != null && mapping.properties() != null && mapping.properties().size() <= 128, kind + "." + label + " 必须包含映射和不超过 128 个属性");
            org.ontograph.metadata.SourceRef.validateDraft(mapping.catalog(), mapping.database(), mapping.table(), kind + "." + label);
            for (String value : Arrays.asList(mapping.table(), mapping.id(), mapping.src(), mapping.dst(), mapping.from(), mapping.to()))
                text(value, 256, kind + "." + label, false);
            for (var columns : Arrays.asList(mapping.idColumns(), mapping.srcColumns(), mapping.dstColumns()))
                if (columns != null) {
                    require(columns.size() <= 8, "草稿键最多 8 个分量");
                    for (String column : columns) {
                        require(column != null, "草稿键分量不能为 null");
                        text(column, 256, "键列", false);
                    }
                }
            mapping.properties().forEach((name, column) -> {
                Schema.ident(name);
                text(name, 128, "属性名", true);
                text(column, 256, "源列", false);
                require(column != null, "源列不能为 null，可使用空字符串表示未填写");
            });
        });
    }

    private static void appearance(Map<String, Appearance> values, Map<String, Schema.Mapping> mappings, boolean edge) {
        require(values.size() <= 256, "编辑器显示配置最多 256 项");
        values.forEach((label, value) -> {
            require(mappings.containsKey(label) && value != null, "显示配置必须引用已有标签 " + label);
            text(value.displayName, 128, "显示名称", false);
            text(value.description, 4000, "说明", false);
            text(value.displayProperty, 128, "画布显示属性", false);
            require(value.displayProperty == null || value.displayProperty.isBlank()
                    || mappings.get(label).properties().containsKey(value.displayProperty),
                    "画布显示属性必须引用已映射属性");
            require(value.color == null || value.color.matches("#[0-9a-fA-F]{6}"), "颜色必须是六位十六进制颜色");
            require(value.x == null && value.y == null || value.x != null && value.y != null
                    && Double.isFinite(value.x) && Double.isFinite(value.y) && Math.abs(value.x) <= 100000 && Math.abs(value.y) <= 100000, "画布坐标不合法");
            require(value.cardinality == null || edge && Set.of("one-to-one", "one-to-many", "many-to-one", "many-to-many").contains(value.cardinality), "关系基数说明不合法");
            if (value.properties != null) value.properties.forEach((name, property) -> {
                require(mappings.get(label).properties().containsKey(name) && property != null, "属性说明必须引用已有属性");
                require(property.type == null || Set.of("string", "integer", "decimal", "double", "boolean", "date", "datetime", "enum", "unknown").contains(property.type), "属性显示类型不合法");
                text(property.description, 2000, "属性说明", false);
                text(property.unit, 64, "单位", false);
                text(property.displayName, 128, "属性显示名称", false);
                require(property.enumValues == null || property.enumValues.size() <= 256, "枚举成员最多256项");
                if (property.enumValues != null) {
                    var seen = new HashSet<String>();
                    for (String member : property.enumValues) {
                        require(member != null && seen.add(member), "枚举成员不能为null或重复");
                        text(member, 256, "枚举成员", false);
                    }
                }
                require(property.enumValues == null || property.enumValues.isEmpty() || "enum".equals(property.type), "非枚举属性不能声明枚举成员");
            });
        });
    }

    public static void validate(Dashboard dashboard, ObjectMapper json) {
        require(dashboard != null, "看板不能为空");
        text(dashboard.title, 128, "看板标题", true);
        require(dashboard.cards != null && dashboard.cards.size() <= 24, "看板必须包含 cards 数组，最多 24 个卡片");
        var ids = new HashSet<String>();
        for (var card : dashboard.cards) {
            require(card != null && card.id != null && card.id.matches("[A-Za-z0-9_-]{1,64}") && ids.add(card.id), "卡片 id 必须合法且唯一");
            text(card.title, 128, "卡片标题", true);
            MappingStore.validateGraph(card.graph);
            if (card.bound()) {
                SchemaPublication.validateId(card.queryId);
                require(card.queryRevision != null && card.queryRevision > 0 && card.cypher == null, "绑定卡片必须指定查询修订且不携带独立Cypher");
                require(card.confirmedVersion == null && card.confirmedBinding == null || card.confirmedVersion != null && card.confirmedVersion > 0
                        && card.confirmedBinding != null && card.confirmedBinding.matches("[a-f0-9]{64}"), "口径确认必须同时包含版本和摘要");
            } else {
                text(card.cypher, 65536, "Cypher", true);
                require(card.queryRevision == null && card.confirmedVersion == null && card.confirmedBinding == null, "独立卡片不能携带查询修订或口径确认");
            }
            require(card.view != null && Set.of("text", "table", "graph").contains(card.view), "卡片类型必须为 text/table/graph");
            require(card.span != null && (card.span == 6 || card.span == 12), "卡片宽度必须为 6 或 12");
            require(card.height != null && card.height >= 160 && card.height <= 800 && card.height % 4 == 0, "卡片高度必须为 160～800 的 4 倍数");
            text(card.parameters, 65536, "参数 JSON", true);
            try {
                var parameters = Schema.strictMapper(json).readTree(card.parameters);
                require(parameters != null && parameters.isObject() && parameters.size() <= 128, "参数必须为不超过 128 项的 JSON 对象");
                int values = 0;
                for (var entry : parameters.properties()) {
                    Schema.ident(entry.getKey());
                    var value = entry.getValue();
                    if (value.isObject()) {
                        require(parameters.size() == 1, "影响范围卡片必须且只能包含一个options参数");
                        Object typed = QueryAssets.mapper(json).convertValue(value, Object.class);
                        var localKind = LocalAnalysisAssets.objectKind(typed);
                        if (localKind != null) LocalAnalysisAssets.validate(localKind, typed);
                        else if (value.has("weightProperty")) WeightedPathAssets.validateValue(typed);
                        else ReachabilityAssets.validateValue(typed);
                        if (!card.bound()) {
                            var call = org.ontograph.parser.CypherSyntax.parse(card.cypher).statement().procedureQuery();
                            require(call != null && "algo".equalsIgnoreCase(call.namespace.getText())
                                            && call.argument.getText().substring(1).equals(entry.getKey()),
                                    "对象参数仅用于唯一同名参数的固定图算法过程");
                            if (localKind != null)
                                require(org.ontograph.planner.LocalGraphProcedures.kind(call) == localKind,
                                        "局部分析卡片参数与过程不匹配");
                            else require((value.has("weightProperty") ? "weightedShortestPath" : "reachability")
                                            .equalsIgnoreCase(call.procedure.getText()),
                                    "算法卡片参数与过程不匹配");
                        }
                        values++;
                    } else if (value.isArray()) {
                        // 文档保留4096个总值的结构预算；运行时再按当前配置检查单个IN列表。
                        // 运行配置调低不能让已有看板变成不可读取的损坏文档。
                        values += value.size();
                        for (var item : value)
                            require(item.isTextual() || item.isNumber(), "列表参数只接受数值或字符串");
                    } else {
                        require(value.isTextual() || value.isNumber(), "参数只接受数值、字符串或列表");
                        values++;
                    }
                    require(values <= 4096, "参数值最多 4096 个");
                }
            } catch (java.io.IOException error) {
                throw new IllegalArgumentException("卡片参数 JSON 格式不合法");
            }
        }
    }
}
