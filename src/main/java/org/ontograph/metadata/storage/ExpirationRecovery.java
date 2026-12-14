package org.ontograph.metadata.storage;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.SortedMap;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 同一冻结观测上的纯字节比较；报告仅供排障，不持有后续操作的锁或写入许可。
 */
public final class ExpirationRecovery {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ExpirationRecovery() {
    }

    public enum State {ORIGINAL, PARTIAL, COMPLETED, CONFLICT}

    public enum Journal {NONE, MATCHED, OTHER_OPERATION}

    public record Counts(int unchanged, int awaiting, int applied, int unexpected, int missing, int extra) {
    }

    public record Assessment(int format, String backend, String planDigest, String sourceDigest,
                             String resultDigest, String observedDigest, Journal journal, State state,
                             boolean resumable, Counts documents) {
    }

    public record Review(String digest, Assessment assessment) {
    }

    /**
     * 候选只按原字节/结果字节分类；无匹配日志的部分FILE结果和任何部分共享库结果都不允许恢复。
     */
    static Review assess(String backend, String planDigest, SnapshotExpiration.Prepared prepared,
                         SortedMap<String, byte[]> current, Journal journal) throws IOException {
        int unchanged = 0, awaiting = 0, applied = 0, unexpected = 0, missing = 0, extra = 0;
        for (var entry : prepared.source().entrySet()) {
            String key = entry.getKey();
            byte[] original = entry.getValue(), result = prepared.result().get(key), observed = current.get(key);
            if (observed == null) missing++;
            else if (Arrays.equals(original, result)) {
                if (Arrays.equals(original, observed)) unchanged++;
                else unexpected++;
            } else if (Arrays.equals(original, observed)) awaiting++;
            else if (Arrays.equals(result, observed)) applied++;
            else unexpected++;
        }
        for (var key : current.keySet()) if (!prepared.source().containsKey(key)) extra++;
        State state;
        if (unexpected + missing + extra > 0 || journal == Journal.OTHER_OPERATION) state = State.CONFLICT;
        else if (awaiting == 0) state = State.COMPLETED; // 无候选时原状态已满足结果。
        else if (applied == 0) state = State.ORIGINAL;
        else state = backend.equals("FILE") && journal == Journal.MATCHED ? State.PARTIAL : State.CONFLICT;
        var assessment = new Assessment(1, backend, planDigest, contentDigest(prepared.source()),
                contentDigest(prepared.result()), contentDigest(current), journal, state,
                state != State.CONFLICT, new Counts(unchanged, awaiting, applied, unexpected, missing, extra));
        return new Review(hash(JSON.writeValueAsBytes(assessment)), assessment);
    }

    /**
     * 与迁移摘要相同的条目编码，不解析未知正文，损坏正文也不会被写入诊断报告。
     */
    private static String contentDigest(SortedMap<String, byte[]> values) throws IOException {
        var entries = new ArrayList<MetadataSnapshots.Entry>();
        for (var entry : values.entrySet()) {
            entries.add(new MetadataSnapshots.Entry(entry.getKey(), MetadataDocuments.graphKey(entry.getKey()),
                    entry.getValue().length, hash(entry.getValue())));
        }
        return hash(JSON.writeValueAsBytes(entries));
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM缺少SHA-256", error);
        }
    }
}
