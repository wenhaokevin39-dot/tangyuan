package tangyuan.vanilla;

import java.util.Arrays;

/**
 * Zero-allocation, scope-nested per-entity ModelPart draw-count stack.
 * Assigns pass indices 0, 1, 2, 3, 4... to repeated draws of the same ModelPart
 * instance within a single entity/BlockEntity render scope.
 */
public final class SeenPartStack {
    private Object[] parts = new Object[64];
    private int[] counts = new int[64];
    private int[] scopeBase = new int[16];
    private int depth;
    private int top;

    public void pushScope() {
        if (depth == scopeBase.length) {
            scopeBase = Arrays.copyOf(scopeBase, scopeBase.length << 1);
        }
        scopeBase[depth++] = top;
    }

    public void popScope() {
        if (depth <= 0) return;
        int base = scopeBase[--depth];
        for (int i = base; i < top; i++) {
            parts[i] = null;
        }
        top = base;
    }

    public int nextLayer(Object part) {
        if (depth <= 0 || part == null) return 0;
        int base = scopeBase[depth - 1];
        for (int i = base; i < top; i++) {
            if (parts[i] == part) {
                return counts[i]++;
            }
        }
        if (top == parts.length) {
            int next = parts.length << 1;
            parts = Arrays.copyOf(parts, next);
            counts = Arrays.copyOf(counts, next);
        }
        parts[top] = part;
        counts[top] = 1;
        top++;
        return 0;
    }

    public void clear() {
        for (int i = 0; i < top; i++) {
            parts[i] = null;
        }
        top = 0;
        depth = 0;
    }

    public int depth() {
        return depth;
    }

    public int top() {
        return top;
    }
}
