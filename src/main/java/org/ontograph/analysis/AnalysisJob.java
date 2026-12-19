package org.ontograph.analysis;

import java.util.List;
import java.util.Map;

import org.ontograph.metadata.Schema;

/** 持久作业格式v1。状态页不返回主体、映射物理表或源数据内容。 */
public final class AnalysisJob {
    public static final int FORMAT = 1;
    public static final String CONSISTENCY = "MATERIALIZED_OBSERVATION";
    public static final List<String> COLUMNS = List.of("elementId", "componentId", "componentSize");
    private AnalysisJob() {}

    public enum State {
        QUEUED, LOADING, COMPUTING, WRITING, CANCEL_REQUESTED,
        SUCCEEDED, CANCELLED, FAILED, INTERRUPTED, EXPIRED;

        public boolean terminal() {
            return this == SUCCEEDED || this == CANCELLED || this == FAILED || this == INTERRUPTED || this == EXPIRED;
        }
    }

    public record Progress(long vertices, long edges, long sqlExecutions, long jdbcRows, long workBytes,
                           Map<String, Long> stageMs) {
        public Progress { stageMs = Map.copyOf(stageMs); }
        public static final Progress EMPTY = new Progress(0, 0, 0, 0, 0, Map.of());
    }
    public record ResultInfo(long rows, long components, long bytes, int pageRows, List<PageInfo> pages,
                             String inputDigest, String mappingDigest, String consistency) {
        public ResultInfo { pages = List.copyOf(pages); }
    }
    public record PageInfo(int index, int rows, int bytes, String digest) {}
    public record Failure(String code, String constraint, Long maximum, Long observed) {}
    public record Record(int format, String id, String graph, String ownerNode, String ownerInstance, String subject,
                         WccProjection projection, Schema schema, String submittedAt, String updatedAt,
                         String expiresAt, State state, Progress progress, Failure failure, ResultInfo result) {}
    public record Status(String id, String graph, String ownerNode, String ownerInstance, WccProjection projection,
                         String submittedAt, String updatedAt, String expiresAt, State state, Progress progress,
                         Failure failure, Long resultRows, Long resultBytes, Long components, String inputDigest, String mappingDigest,
                         String consistency) {}
    public record Page(List<String> columns, List<List<Object>> rows, String nextAfter, String inputDigest,
                       long mappingVersion) {
        public Page { columns = List.copyOf(columns); rows = List.copyOf(rows); }
    }
    public record Listing(String ownerNode, String instanceId, List<String> availableNodes, List<Status> items, String nextAfter) {
        public Listing { availableNodes = List.copyOf(availableNodes); items = List.copyOf(items); }
    }

    public static Status status(Record value) {
        var result = value.result();
        return new Status(value.id(), value.graph(), value.ownerNode(), value.ownerInstance(), value.projection(),
                value.submittedAt(), value.updatedAt(), value.expiresAt(), value.state(), value.progress(), value.failure(),
                result == null ? null : result.rows(), result == null ? null : result.bytes(), result == null ? null : result.components(),
                result == null ? null : result.inputDigest(), result == null ? null : result.mappingDigest(),
                result == null ? null : result.consistency());
    }
}
