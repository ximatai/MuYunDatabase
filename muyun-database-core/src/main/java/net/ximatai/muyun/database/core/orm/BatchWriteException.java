package net.ximatai.muyun.database.core.orm;

/** Identifies the range of input rows associated with the failure. Positions are zero-based. */
public final class BatchWriteException extends RuntimeException {

    private final int fromIndex;
    private final int toIndex;

    BatchWriteException(int fromIndex, int toIndex, RuntimeException cause) {
        super("Batch write failed for input range [" + fromIndex + ", " + toIndex + "): "
                + cause.getMessage(), cause);
        this.fromIndex = fromIndex;
        this.toIndex = toIndex;
    }

    public int fromIndex() {
        return fromIndex;
    }

    public int toIndex() {
        return toIndex;
    }
}
