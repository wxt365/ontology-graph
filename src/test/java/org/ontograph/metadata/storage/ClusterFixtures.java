package org.ontograph.metadata.storage;

import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 隔离验收的故障夹具；显式创建登记/确认断点，不能随运行包发布。
 */
public final class ClusterFixtures {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !Set.of("claim", "confirmed", "lease").contains(args[0]))
            throw new IllegalArgumentException("无效夹具操作");
        try (var support = new MetadataTestSupport()) {
            var repository = new ClusterRepository(support.database);
            repository.verify();
            String instance = System.getenv("GRAPH_TEST_CLUSTER_OWNER");
            Map<String, Object> result;
            if (args[0].equals("lease")) {
                var node = repository.node(instance);
                result = Map.of("live", node != null && node.live() && !node.state().equals("STOPPED"));
            } else {
                String graph = System.getenv("GRAPH_TEST_CLUSTER_GRAPH"), subject = System.getenv("GRAPH_TEST_CLUSTER_SUBJECT"), id = UUID.randomUUID().toString();
                if (graph == null || !graph.startsWith("route-"))
                    throw new IllegalArgumentException("夹具仅接受随机路由测试图");
                repository.claim(subject, graph, id, "/graphs/" + graph + "/query", instance, 3600000);
                if (args[0].equals("confirmed")) repository.confirm(subject, graph, id, instance);
                result = Map.of("id", id, "instanceId", instance, "reserved", args[0].equals("confirmed"));
            }
            System.out.println("CLUSTER_FIXTURE " + new ObjectMapper().writeValueAsString(result));
        }
    }
}
