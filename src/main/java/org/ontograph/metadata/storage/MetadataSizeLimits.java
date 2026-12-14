package org.ontograph.metadata.storage;

import java.io.IOException;

/**
 * 当前元数据读写及离线迁移的共同边界，集中维护以免出现“能写入、读不回”的文档。
 * 这些是已发布读取合同，不随实例运行配置缩小；扩大时须同步评估批量读取、共享库存储和迁移工具。
 * 数值限制序列化后的UTF-8字节，不是字符数，也不表示JSON解析的堆内存峰值。
 */
public final class MetadataSizeLimits {
    /** 映射含当前版本、历史及发布关联，读写共用4 MiB。 */
    public static final int MAPPING_BYTES = 4 * 1024 * 1024;
    /** 草稿、看板的基础文档上限，分页读取按此值计算批次规模。 */
    public static final int WORKBENCH_DOCUMENT_BYTES = 1024 * 1024;
    /** 不可变模型和带校验摘要的查询修订，独立于基础文档，避免隐含倍数规则。 */
    public static final int WORKBENCH_REVISION_BYTES = 2 * 1024 * 1024;
    /** 草稿诊断与发布影响报告；同时是共享库单文档及批量读取的最大字节预算。 */
    public static final int DOCUMENT_BYTES = 8 * 1024 * 1024;
    /** 发布影响清单的聚合内存预算，不是单份存储文档的上限。 */
    public static final long WORKBENCH_INVENTORY_BYTES = 16L * 1024 * 1024;
    /** 查询修订到期凭据的小记录格式，不包含原查询正文。 */
    public static final int EXPIRATION_MARKER_BYTES = 16 * 1024;
    /** 离线迁移一次完整载入，文档数及总字节共同防止无界分配，不自动分批破坏引用一致性。 */
    public static final int SNAPSHOT_DOCUMENTS = 10_000;
    public static final long SNAPSHOT_TOTAL_BYTES = 256L * 1024 * 1024;
    /** 清单为独立元数据；遍历条目还包含目录、锁文件等，因此单独计数。 */
    public static final int SNAPSHOT_MANIFEST_BYTES = 4 * 1024 * 1024;
    public static final int SNAPSHOT_DIRECTORY_ENTRIES = 30_000;

    private MetadataSizeLimits() {
    }

    public static String exceeded(String kind, long maximum, long observed) {
        return kind + "超过字节预算：限制=" + maximum + "字节，当前=" + observed + "字节";
    }

    /** 在JSON解码前检查，以覆盖文件、共享库和直接调用编解码器的入口。 */
    public static void checkRead(byte[] value, int maximum, String kind) throws IOException {
        if (value != null && value.length > maximum) {
            throw new IOException(exceeded(kind, maximum, value.length));
        }
    }
}
