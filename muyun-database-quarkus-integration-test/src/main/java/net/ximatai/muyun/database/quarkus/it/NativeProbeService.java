package net.ximatai.muyun.database.quarkus.it;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import net.ximatai.muyun.database.core.IDatabaseOperations;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;

import java.util.List;

@ApplicationScoped
public class NativeProbeService {

    @Inject
    NativeProbeResource.NativeProbeRepository repository;

    @Inject
    @SuppressWarnings("rawtypes")
    IDatabaseOperations operations;

    @Transactional
    public void insertAndRollback(String id) {
        repository.insert(new NativeProbeResource.NativeProbeEntity(id, "tx"));
        repository.rename(id, "tx-sql");
        IDatabaseOperations<?> database = operations;
        database.inWriteBatch(tx -> {
            var snapshot = tx.getDBInfo();
            var table = snapshot.getSchema("public").getTable("quarkus_native_probe");
            if (snapshot != tx.getDBInfo() || !table.contains("v_name")
                    || !List.of("id").equals(table.getPrimaryKey().columns())) {
                throw new AssertionError("Expected reusable transaction metadata with columns and primary key");
            }
            var result = repository.insertBatch(
                    List.of(new NativeProbeResource.NativeProbeEntity(id + "-mapped", "batch")), 1);
            if (result.rows().size() != 1) {
                throw new AssertionError("Expected one mapped batch row");
            }
            return null;
        });
        try {
            repository.insertViaSqlBatch(List.of(id + "-sql", id), "batch SQL");
        } catch (UnableToExecuteStatementException expected) {
            throw new ExpectedRollback(expected);
        }
        throw new AssertionError("The duplicate key in the second SQL batch chunk should fail");
    }

    static final class ExpectedRollback extends RuntimeException {
        ExpectedRollback(UnableToExecuteStatementException cause) {
            super("force rollback", cause);
        }
    }
}
