package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.builder.TableWrapper;

import java.util.Objects;

public class SchemaManager {
    private final IDatabaseOperations<?> operations;

    public SchemaManager(IDatabaseOperations<?> operations) {
        this.operations = Objects.requireNonNull(operations, "operations must not be null");
    }

    public boolean ensureTable(TableWrapper table) {
        return ensureTable(table, MigrationOptions.execute()).isChanged();
    }

    public MigrationResult ensureTable(TableWrapper table, MigrationOptions options) {
        Objects.requireNonNull(table, "table must not be null");
        MigrationOptions safeOptions = options == null ? MigrationOptions.execute() : options;
        return operations.withFreshTableInfo(table, (schema, info) -> {
            SchemaMigrationPlanner.Plan plan = new SchemaMigrationPlanner(operations, info).plan(schema, table);
            return SchemaMigrationExecutor.run(operations, schema + "." + table.getName(), plan, safeOptions);
        });
    }
}
