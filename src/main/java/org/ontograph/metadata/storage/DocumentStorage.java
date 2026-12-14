package org.ontograph.metadata.storage;

import java.io.IOException;
import java.sql.SQLException;
import java.util.*;

/**
 * 不依赖Path的文档/分页/事务合同，两种后端实际实现相同入口。
 */
public interface DocumentStorage {
    /** 已发布图、工作台可见图和看板所属图使用不同索引范围，不能把查询资产目录当成全部图目录。 */
    /**
     * 已发布、工作台和看板所属图使用不同索引范围。
     */

    enum GraphListing {PUBLISHED, WORKBENCH, BOARD_OWNERS}

    @FunctionalInterface
    interface Work<T> {
        T run() throws IOException, SQLException;
    }

    @FunctionalInterface
    interface IoWork<T> {
        T run() throws IOException;
    }

    /**
     * 单次遍历的可关闭命名空间视图；调用方必须用try-with-resources关闭FILE目录句柄。
     */
    interface Entries extends Iterable<DocumentKey>, AutoCloseable {
        @Override
        void close() throws IOException;
    }

    /**
     * 文档缺失返回null；正文超过limit字节必须失败，不能返回截断后仍可解析的部分JSON。
     */
    byte[] read(DocumentKey key, int limit) throws IOException;

    void write(DocumentKey key, byte[] value) throws IOException;

    /**
     * 按输入键的选择顺序返回存在的文档；公共外观额外限制总内存预算，JDBC可合并为一次IN查询。
     */
    Map<DocumentKey, byte[]> readBatch(Collection<DocumentKey> keys, int limit) throws IOException;

    /**
     * 返回标识而非正文；after为排他游标，调用方可以多取一项判断是否还有下一页。
     */
    List<String> uuidNames(DocumentKey namespace, String after, int limit) throws IOException;

    List<String> graphNames(GraphListing listing, String after, int limit) throws IOException;

    boolean exists(DocumentKey key) throws IOException;

    boolean isDirectory(DocumentKey namespace) throws IOException;

    Entries entries(DocumentKey namespace, boolean jsonOnly) throws IOException;

    void createDirectories(DocumentKey namespace) throws IOException;

    boolean shared();

    boolean inTransaction();

    /**
     * JDBC在给定图集合上执行事务；FILE仅调用回调，原子替换/提交点由上层Store维护，并非多文档回滚。
     */
    <T> T transaction(Collection<String> graphs, Work<T> work) throws IOException, SQLException;

    <T> T transactionIo(Collection<String> graphs, IoWork<T> work) throws IOException;
}
