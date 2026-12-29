package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.mockito.Mockito.*;

/**
 * 独立测试进程只在临时状态的持久化边界退出；中断钩子不进入正式程序。
 */
public final class FileExpirationWorker {
    private FileExpirationWorker() {
    }

    public static void main(String[] args) throws Exception {
        Path state = Path.of(args[0]).toRealPath();
        String boundary = args[4];
        var updates = new AtomicInteger();
        try (var writes = mockStatic(MappingStore.class,
                withSettings().mockMaker("mock-maker-inline").defaultAnswer(CALLS_REAL_METHODS))) {
            writes.when(() -> MappingStore.writeAtomically(any(Path.class), any(byte[].class))).thenAnswer(call -> {
                call.callRealMethod();
                Path path = call.getArgument(0);
                boolean stop = boundary.equals("marker") && path.equals(state.resolve(".query-expiration-pending"));
                if (path.startsWith(state.resolve(".workbench/query-history"))) {
                    stop |= Integer.toString(updates.incrementAndGet()).equals(boundary);
                }
                if (stop) {
                    System.out.println("FILE_EXPIRATION_INTERRUPTED " + boundary);
                    System.out.flush();
                    Runtime.getRuntime().halt(29);
                }
                return null;
            });
            MetadataSnapshots.expireFile(state, Path.of(args[1]), Path.of(args[2]),
                    MetadataMigrationTest.TOKEN, args[3], Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY));
        }
        throw new AssertionError("未命中测试中断边界");
    }
}
