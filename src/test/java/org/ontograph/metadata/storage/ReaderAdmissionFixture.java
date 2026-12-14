package org.ontograph.metadata.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 真实存储对象配合可控JDBC依赖；不修改产品可见性，也不依赖final类Mock或真实端口。
 */
public final class ReaderAdmissionFixture {
    public final AtomicBoolean failing = new AtomicBoolean(), blocking = new AtomicBoolean();
    public final AtomicInteger reads = new AtomicInteger();
    public final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    public final MetadataStorage storage = file();

    public static MetadataStorage file() {
        return new MetadataStorage(new MetadataStorage.Properties(MetadataStorage.Mode.FILE, "", "", "", 4, 0, 3000, 1000, 5));
    }

    public ReaderAdmissionFixture() throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            var statement = mock(PreparedStatement.class);
            var rows = mock(ResultSet.class);
            when(rows.next()).thenReturn(true, false);
            when(rows.getInt(1)).thenReturn(2);
            when(statement.executeQuery()).thenAnswer(query -> {
                reads.incrementAndGet();
                if (blocking.get()) {
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                }
                if (failing.get()) throw new SQLException("private-database-detail", "08006");
                return rows;
            });
            return statement;
        });
        var field = MetadataStorage.class.getDeclaredField("database");
        field.setAccessible(true);
        field.set(storage, new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 5));
    }
}
