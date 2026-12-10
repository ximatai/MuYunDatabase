package net.ximatai.muyun.database.core.metadata;

import net.ximatai.muyun.database.core.IMetaDataLoader;
import net.ximatai.muyun.database.core.builder.TableBase;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public class DBTable extends TableBase {
    private final IMetaDataLoader iMetaDataLoader;

    private String description;

    private final LazyMetadata<Map<String, DBColumn>> columns = new LazyMetadata<>();
    private final LazyMetadata<List<DBIndex>> indexes = new LazyMetadata<>();
    private final LazyMetadata<Optional<DBPrimaryKey>> primaryKey = new LazyMetadata<>();
    private final LazyMetadata<List<DBUniqueConstraint>> uniqueConstraints = new LazyMetadata<>();
    private final LazyMetadata<List<DBForeignKey>> foreignKeys = new LazyMetadata<>();

    public DBTable(IMetaDataLoader iMetaDataLoader) {
        this.iMetaDataLoader = iMetaDataLoader;
    }

    public DBTable setName(String name) {
        this.name = name;
        return this;
    }

    public DBTable setSchema(String schema) {
        this.schema = schema;
        return this;
    }

    public String getDescription() {
        return description;
    }

    public DBTable setDescription(String description) {
        this.description = description;
        return this;
    }

    public Map<String, DBColumn> getColumnMap() {
        return columns.get(iMetaDataLoader, () -> iMetaDataLoader.getColumnMap(schema, name));
    }

    public List<DBIndex> getIndexList() {
        return indexes.get(iMetaDataLoader, () -> iMetaDataLoader.getIndexList(schema, name));
    }

    public boolean contains(String column) {
        if (column == null) {
            return false;
        }
        return getColumn(column) != null;
    }

    public DBColumn getColumn(String column) {
        Objects.requireNonNull(column);
        return getColumnMap().get(column);
    }

    public void resetColumns() {
        columns.reset();
    }

    public void resetIndexes() {
        indexes.reset();
    }

    public DBPrimaryKey getPrimaryKey() {
        return primaryKey.get(iMetaDataLoader, () -> Optional.ofNullable(iMetaDataLoader.getPrimaryKey(schema, name)))
                .orElse(null);
    }

    public List<DBUniqueConstraint> getUniqueConstraints() {
        return uniqueConstraints.get(iMetaDataLoader, () -> iMetaDataLoader.getUniqueConstraints(schema, name));
    }

    public List<DBForeignKey> getForeignKeys() {
        return foreignKeys.get(iMetaDataLoader, () -> iMetaDataLoader.getForeignKeys(schema, name));
    }

    /**
     * Captures the column metadata for an operation that will bind values later.
     * The returned table uses those columns even if the binding opens a transaction.
     */
    public DBTable withColumnSnapshot() {
        Map<String, DBColumn> snapshot = getColumnMap();
        return new DBTable(iMetaDataLoader) {
            @Override
            public Map<String, DBColumn> getColumnMap() {
                return snapshot;
            }
        }.setName(name).setSchema(schema).setDescription(description);
    }

    private static final class LazyMetadata<T> {
        private volatile AtomicReference<T> generation = new AtomicReference<>();

        T get(IMetaDataLoader loader, Supplier<T> read) {
            var current = generation;
            return loader.withTableMetadataCache(current.get() != null, cacheable -> {
                if (!cacheable) {
                    return read.get();
                }
                T cached = current.get();
                if (cached != null) {
                    return cached;
                }

                // Concurrent callers may query independently. Only the first
                // result goes into this generation, even if a reset overlapped it.
                T value = read.get();
                T previous = current.compareAndExchange(null, value);
                return previous == null ? value : previous;
            });
        }

        void reset() {
            generation = new AtomicReference<>();
        }
    }
}
