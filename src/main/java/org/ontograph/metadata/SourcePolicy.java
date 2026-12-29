package org.ontograph.metadata;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 服务启动时冻结允许范围；Doris 的实时授权独立于部署配置，每次访问重新检查。 */
@ConfigurationProperties("graph.source")
public record SourcePolicy(@DefaultValue("false") boolean multiDatabaseEnabled,
                           List<Scope> allowed) {
    public static final SourcePolicy SINGLE = new SourcePolicy(false, List.of());
    private static final Set<String> SYSTEM = Set.of("information_schema", "mysql", "__internal_schema",
            "performance_schema", "sys");

    public record Scope(String catalog, List<String> databases, List<String> databasePrefixes,
                        String connector, Long catalogId) {
        public Scope {
            Schema.ident(catalog);
            if (SourceRef.INTERNAL.equals(catalog)) {
                if (connector != null || catalogId != null)
                    throw new IllegalArgumentException("internal 无需指定连接器和 Catalog ID");
            } else if (!"jdbc-mysql".equals(connector) || catalogId == null || catalogId <= 0) {
                throw new IllegalArgumentException("外部来源仅支持固定 Catalog ID 的 jdbc-mysql");
            }
            databases = names(databases);
            databasePrefixes = names(databasePrefixes);
            if (databases.isEmpty() && databasePrefixes.isEmpty())
                throw new IllegalArgumentException("来源范围必须提供库名或前缀");
            if (databases.stream().anyMatch(SourcePolicy::system))
                throw new IllegalArgumentException("不允许映射系统库");
        }

        private static List<String> names(List<String> names) {
            if (names == null) return List.of();
            names.forEach(Schema::ident);
            return List.copyOf(names);
        }

        boolean contains(String name) {
            return databases.contains(name) || databasePrefixes.stream().anyMatch(name::startsWith);
        }
    }

    public SourcePolicy {
        allowed = allowed == null ? List.of() : List.copyOf(allowed);
        if (allowed.stream().map(Scope::catalog).distinct().count() != allowed.size())
            throw new IllegalArgumentException("每个 Catalog 只能配置一次");
        if (multiDatabaseEnabled && allowed.isEmpty())
            throw new IllegalArgumentException("多库模式须配置 graph.source.allowed");
    }

    /** 启动探测仅确定单库部署的访问边界，不为任何映射补写来源。 */
    public SourcePolicy bind(String database) {
        if (multiDatabaseEnabled) return this;
        return new SourcePolicy(false, List.of(new Scope(SourceRef.INTERNAL, List.of(database),
                List.of(), null, null)));
    }

    private static boolean system(String name) {
        return SYSTEM.contains(name.toLowerCase(Locale.ROOT));
    }

    public boolean allows(String catalog, String database) {
        return database != null && database.matches("[A-Za-z_][A-Za-z_0-9]*") && !system(database)
                && allowed.stream().anyMatch(scope -> scope.catalog().equals(catalog) && scope.contains(database));
    }

    public void checkCatalog(String catalog) {
        Schema.ident(catalog);
        if (!SourceRef.INTERNAL.equals(catalog) && allowed.stream().noneMatch(s -> s.catalog().equals(catalog)))
            throw SourceFailure.unsupported();
    }

    public void check(String catalog, String database) {
        SourceRef.validateLocation(catalog, database, "source");
        checkCatalog(catalog);
        if (!allows(catalog, database)) throw SourceFailure.denied();
    }

    public void check(Schema schema) {
        long external = java.util.stream.Stream.concat(schema.vertices().values().stream(), schema.edges().values().stream())
                .map(Schema.Mapping::catalog).filter(name -> name != null && !SourceRef.INTERNAL.equals(name))
                .distinct().limit(2).count();
        if (external > 1) throw SourceFailure.unsupported();
        var mappings = java.util.stream.Stream.concat(schema.vertices().values().stream(), schema.edges().values().stream())
                .filter(m -> m.table() != null && !m.table().isBlank() || m.catalog() != null || m.database() != null)
                .toList();
        // 独立构造的离线服务没有启动探测，只接受同一 internal 库。
        if (!multiDatabaseEnabled && allowed.isEmpty() && !mappings.isEmpty()) {
            var first = mappings.getFirst();
            SourceRef.validateLocation(first.catalog(), first.database(), "source");
            var single = bind(first.database());
            mappings.forEach(mapping -> single.check(mapping.catalog(), mapping.database()));
            return;
        }
        mappings.forEach(mapping -> check(mapping.catalog(), mapping.database()));
    }
}
