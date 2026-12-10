package net.ximatai.muyun.database.core.orm;

import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A checkpoint after a row, carrying its complete effective sort key. */
public record SeekCursor(String table, List<Order> order, List<Object> values) {
    public SeekCursor {
        Objects.requireNonNull(table, "table must not be null");
        order = List.copyOf(order);
        values = Collections.unmodifiableList(new ArrayList<>(values));
        if (order.isEmpty() || order.size() != values.size()) {
            throw new IllegalArgumentException("cursor order and values must have the same nonzero size");
        }
    }

    /** Physical column name and direction after metadata resolution. */
    public record Order(String column, SortDirection direction) {
        public Order {
            Objects.requireNonNull(column, "column must not be null");
            Objects.requireNonNull(direction, "direction must not be null");
        }
    }
}
