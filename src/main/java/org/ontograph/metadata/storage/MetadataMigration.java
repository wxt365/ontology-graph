package org.ontograph.metadata.storage;

import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 不启动HTTP、Bolt或Doris连接的维护命令；数据库凭据仅从环境读取。
 */
public final class MetadataMigration {
    private MetadataMigration() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException(
                "需要文件/数据库维护、inspect/import-review、retention-plan或query-expiration-plan/build命令");
        Object result;
        String command = args[0];
        if (command.startsWith("db-")) {
            try (var storage = new MetadataStorage(properties())) {
                var database = storage.database();
                if (database == null) throw new IllegalArgumentException("数据库命令必须配置POSTGRESQL或MYSQL");
                result = switch (command) {
                    case "db-status" -> {
                        count(args, 1);
                        yield database.maintenanceStatus();
                    }
                    case "db-reader-floor-status" -> {
                        count(args, 1);
                        yield database.readerFloor();
                    }
                    case "db-reader-floor-enable" -> {
                        count(args, 3);
                        yield database.enableReaderFloor(args[1], args[2]);
                    }
                    case "db-freeze" -> {
                        count(args, 2);
                        yield database.freeze(args[1]);
                    }
                    case "db-thaw" -> {
                        count(args, 2);
                        yield database.thaw(args[1]);
                    }
                    case "db-export" -> {
                        count(args, 3);
                        yield MetadataSnapshots.exportDatabase(database, Path.of(args[1]), args[2]);
                    }
                    case "db-import" -> {
                        count(args, 3);
                        yield MetadataSnapshots.importDatabase(database, Path.of(args[1]), args[2]);
                    }
                    case "db-import-confirmed" -> {
                        count(args, 5);
                        yield MetadataSnapshots.importDatabase(database, Path.of(args[1]), args[2],
                                new MetadataSnapshots.ImportApproval(args[3], capabilities(args[4])));
                    }
                    case "db-query-expiration-apply" -> {
                        count(args, 6);
                        yield MetadataSnapshots.expireDatabase(database, Path.of(args[1]), Path.of(args[2]),
                                args[3], args[4], capabilities(args[5]));
                    }
                    case "db-query-expiration-review" -> {
                        count(args, 5);
                        yield MetadataSnapshots.reviewDatabaseExpiration(database, Path.of(args[1]), Path.of(args[2]),
                                args[3], args[4]);
                    }
                    default -> throw new IllegalArgumentException("未知数据库迁移命令");
                };
            }
        } else result = switch (command) {
            case "file-status" -> {
                count(args, 2);
                yield MetadataMaintenance.fileStatus(Path.of(args[1]));
            }
            case "file-reader-floor-status" -> {
                count(args, 2);
                yield FileReaderFloor.status(Path.of(args[1]));
            }
            case "file-reader-floor-enable" -> {
                count(args, 4);
                yield FileReaderFloor.enable(Path.of(args[1]), args[2], args[3]);
            }
            case "file-freeze" -> {
                count(args, 3);
                yield MetadataMaintenance.freezeFile(Path.of(args[1]), args[2]);
            }
            case "file-thaw" -> {
                count(args, 3);
                yield MetadataMaintenance.thawFile(Path.of(args[1]), args[2]);
            }
            case "file-export" -> {
                count(args, 4);
                yield MetadataSnapshots.exportFile(Path.of(args[1]), Path.of(args[2]), args[3]);
            }
            case "file-import" -> {
                count(args, 4);
                yield MetadataSnapshots.importFile(Path.of(args[1]), Path.of(args[2]), args[3]);
            }
            case "file-import-confirmed" -> {
                count(args, 6);
                yield MetadataSnapshots.importFile(Path.of(args[1]), Path.of(args[2]), args[3],
                        new MetadataSnapshots.ImportApproval(args[4], capabilities(args[5])));
            }
            case "file-query-expiration-apply" -> {
                count(args, 7);
                yield MetadataSnapshots.expireFile(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]),
                        args[4], args[5], capabilities(args[6]));
            }
            case "file-query-expiration-review" -> {
                count(args, 6);
                yield MetadataSnapshots.reviewFileExpiration(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]),
                        args[4], args[5]);
            }
            case "inspect" -> {
                count(args, 2);
                yield MetadataSnapshots.inspect(Path.of(args[1]));
            }
            case "import-review" -> {
                count(args, 2);
                yield MetadataSnapshots.reviewImport(Path.of(args[1]));
            }
            case "runtime-review" -> {
                count(args, 3);
                yield RuntimeCapabilityReview.review(Path.of(args[1]), Path.of(args[2]),
                        env("GRAPH_PROBE_HTTP_USER", ""), env("GRAPH_PROBE_HTTP_PASSWORD", ""));
            }
            case "retention-plan" -> {
                count(args, 4);
                var policy = new MetadataRetention.Policy(Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                yield MetadataSnapshots.retention(Path.of(args[1]), policy);
            }
            case "query-expiration-plan" -> {
                count(args, 6);
                yield MetadataSnapshots.expirationPlan(Path.of(args[1]), Path.of(args[2]),
                        Integer.parseInt(args[3]), args[4], args[5]);
            }
            case "query-expiration-build" -> {
                count(args, 5);
                yield MetadataSnapshots.expire(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), args[4]);
            }
            default -> throw new IllegalArgumentException("未知文件迁移命令");
        };
        System.out.println("METADATA_MIGRATION " + new ObjectMapper().writeValueAsString(result));
        if (result instanceof RuntimeCapabilityReview.Report review && !review.assessment().passed()) {
            throw new IllegalStateException("运行实例能力预检未通过");
        }
        if (result instanceof ExpirationRecovery.Review review && !review.assessment().resumable()) {
            throw new IllegalStateException("到期维护状态存在冲突，请保持冻结并核对原计划");
        }
    }

    /** 确认命令仍使用一个参数位置，以逗号分隔多项能力；不接受空项、重复项或未知要求。 */
    static java.util.Set<String> capabilities(String source) {
        if (source == null || source.length() > 8192) throw new IllegalArgumentException("读取能力确认不合法");
        var result = new java.util.TreeSet<String>();
        for (String capability : source.split(",", -1)) {
            MetadataReaderFloor.validateCapability(capability);
            if (!result.add(capability)) throw new IllegalArgumentException("读取能力确认不能重复");
        }
        return java.util.Set.copyOf(result);
    }

    private static MetadataStorage.Properties properties() {
        return new MetadataStorage.Properties(MetadataStorage.Mode.valueOf(env("GRAPH_METADATA_MODE", "FILE")), env("GRAPH_METADATA_JDBC_URL", ""),
                env("GRAPH_METADATA_USER", ""), env("GRAPH_METADATA_PASSWORD", ""), 2, 0, 3000, 1000,
                Integer.parseInt(env("GRAPH_METADATA_STATEMENT_TIMEOUT_SECONDS", "30")));
    }

    private static String env(String key, String fallback) {
        return System.getenv().getOrDefault(key, fallback);
    }

    private static void count(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException("命令参数数量不合法");
    }
}
