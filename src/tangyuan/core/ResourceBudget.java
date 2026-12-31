package tangyuan.core;

/** Render-thread only. Amounts describe retained payload, not total process memory. */
public interface ResourceBudget {
    enum Domain { HEAP, GPU }
    Domain domain();
    long retainedBytes();
    long trimTo(long targetBytes);
}
