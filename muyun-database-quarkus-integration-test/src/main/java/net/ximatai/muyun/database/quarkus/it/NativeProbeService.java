package net.ximatai.muyun.database.quarkus.it;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;

import java.util.List;

@ApplicationScoped
public class NativeProbeService {

    @Inject
    NativeProbeResource.NativeProbeRepository repository;

    @Transactional
    public void insertAndRollback(String id) {
        repository.insert(new NativeProbeResource.NativeProbeEntity(id, "tx"));
        repository.rename(id, "tx-sql");
        repository.insertBatch(List.of(new NativeProbeResource.NativeProbeEntity(id + "-mapped", "batch")), 1);
        try {
            repository.insertViaSqlBatch(List.of(id + "-sql", id), "batch SQL");
        } catch (UnableToExecuteStatementException expected) {
            throw new IllegalStateException("force rollback", expected);
        }
        throw new AssertionError("The duplicate key in the second SQL batch chunk should fail");
    }
}
