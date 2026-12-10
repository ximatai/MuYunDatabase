package net.ximatai.muyun.database.core.metadata;

import net.ximatai.muyun.database.core.IMetaDataLoader;
import net.ximatai.muyun.database.core.builder.TableBase;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public class DBTable extends TableBase {
    private final IMetaDataLoader iMetaDataLoader;

    private String description;

    private Map<String, DBColumn> columnMap;

    private List<DBIndex> indexList;
    private DBPrimaryKey primaryKey;
    private boolean primaryKeyLoaded;
    private List<DBUniqueConstraint> uniqueConstraints;
    private List<DBForeignKey> foreignKeys;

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

    public synchronized Map<String, DBColumn> getColumnMap() {
        if (columnMap == null) {
            columnMap = iMetaDataLoader.getColumnMap(schema, name);
        }
        return columnMap;
    }

    public synchronized List<DBIndex> getIndexList() {
        if (indexList == null) {
            indexList = iMetaDataLoader.getIndexList(schema, name);
        }
        return indexList;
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

    public synchronized void resetColumns() {
        this.columnMap = null;
    }

    public synchronized void resetIndexes() {
        this.indexList = null;
    }

    public synchronized DBPrimaryKey getPrimaryKey() {
        if (!primaryKeyLoaded) {
            primaryKey = iMetaDataLoader.getPrimaryKey(schema, name);
            primaryKeyLoaded = true;
        }
        return primaryKey;
    }

    public synchronized List<DBUniqueConstraint> getUniqueConstraints() {
        if (uniqueConstraints == null) {
            uniqueConstraints = iMetaDataLoader.getUniqueConstraints(schema, name);
        }
        return uniqueConstraints;
    }

    public synchronized List<DBForeignKey> getForeignKeys() {
        if (foreignKeys == null) {
            foreignKeys = iMetaDataLoader.getForeignKeys(schema, name);
        }
        return foreignKeys;
    }
}
