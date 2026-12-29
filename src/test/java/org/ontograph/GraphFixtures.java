package org.ontograph;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.Schema;

/** 仅在测试侧把示例的 graph_demo 指向本轮创建的独立库，测试结束即恢复。 */
public final class GraphFixtures {
    private static final ThreadLocal<String> DATABASE = ThreadLocal.withInitial(() -> "graph_demo");

    private GraphFixtures() {}

    public static AutoCloseable use(String name) {
        Schema.ident(name);
        var previous = DATABASE.get();
        DATABASE.set(name);
        return () -> DATABASE.set(previous);
    }

    public static String database() {
        return DATABASE.get();
    }

    public static String read(Path path) throws IOException {
        return Files.readString(path).replace("\"graph_demo\"", "\"" + database() + "\"");
    }

    public static Schema load(Path path) throws IOException {
        return Schema.validate(Schema.strictMapper(new ObjectMapper()).readValue(read(path), Schema.class));
    }

    public static Schema.Mapping mapping(String table, String id, String from, String to, String src, String dst,
                                         Map<String, String> properties) {
        return mapping(table, id, from, to, src, dst, properties, null, null, null);
    }

    public static Schema.Mapping mapping(String table, String id, String from, String to, String src, String dst,
                                         Map<String, String> properties, List<String> ids,
                                         List<String> sources, List<String> targets) {
        return new Schema.Mapping(table, id, from, to, src, dst, properties, ids, sources, targets,
                "internal", database());
    }
}
