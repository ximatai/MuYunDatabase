package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;

final class SchemaMigrationExecutor {

    private SchemaMigrationExecutor() {}

    static MigrationResult run(IDatabaseOperations<?> operations, String tableName,
                               SchemaMigrationPlanner.Plan plan, MigrationOptions safeOptions) {
        if (!plan.isChanged()) {
            return MigrationResult.empty(safeOptions);
        }
        if (safeOptions.isStrict() && plan.hasNonAdditive()) {
            throw new OrmException(
                    OrmException.Code.STRICT_MIGRATION_REJECTED,
                    "Strict migration rejected non-additive changes for table " + tableName + ": "
                            + plan.changes().stream()
                            .filter(MigrationChange::isNonAdditive)
                            .map(change -> change.getType() + "(" + change.getTarget() + ", " + change.getRisk() + ")")
                            .toList()
            );
        }
        if (safeOptions.isDryRun()) {
            return new MigrationResult(true, true, plan.changes());
        }
        Throwable executionFailure = null;
        try {
            for (int index = 0; index < plan.changes().size(); index++) {
                MigrationChange change = plan.changes().get(index);
                try {
                    operations.execute(change.getSql());
                } catch (RuntimeException | Error failure) {
                    failure.addSuppressed(new IllegalStateException("Schema migration for " + tableName
                            + " failed at step " + (index + 1) + " of " + plan.changes().size()
                            + " (" + change.getType() + " " + change.getTarget() + ")"));
                    throw failure;
                }
            }
        } catch (RuntimeException | Error failure) {
            executionFailure = failure;
            throw failure;
        } finally {
            // Some databases auto-commit DDL. If a later statement fails, the
            // metadata snapshot must still be discarded before a retry plans
            // against the partially-applied schema.
            try {
                operations.getMetaDataLoader().resetInfo();
            } catch (RuntimeException | Error resetFailure) {
                if (executionFailure == null) {
                    throw resetFailure;
                }
                executionFailure.addSuppressed(resetFailure);
            }
        }
        return new MigrationResult(true, false, plan.changes());
    }
}
