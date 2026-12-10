package net.ximatai.muyun.database.core.orm;

import java.sql.Statement;
import java.util.List;
import java.util.OptionalLong;

/** JDBC results in input order. A count can be {@link Statement#SUCCESS_NO_INFO}. */
public record BatchWriteResult<ID>(List<Row<ID>> rows) {

    public BatchWriteResult {
        rows = List.copyOf(rows);
    }

    public OptionalLong totalAffectedRows() {
        if (rows.stream().anyMatch(row -> row.affectedRows() == Statement.SUCCESS_NO_INFO)) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(rows.stream().mapToLong(Row::affectedRows).sum());
    }

    public record Row<ID>(ID id, int affectedRows) {
    }
}
