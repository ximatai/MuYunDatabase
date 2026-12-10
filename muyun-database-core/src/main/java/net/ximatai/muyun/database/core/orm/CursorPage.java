package net.ximatai.muyun.database.core.orm;

import java.util.List;

/**
 * A bounded page with a checkpoint for its last returned row. A nonempty final page retains its
 * checkpoint so a caller can continue with rows that become visible later.
 */
public record CursorPage<T>(List<T> records, SeekCursor nextCursor, boolean hasMore) {
    public CursorPage {
        records = List.copyOf(records);
    }
}
