package tangyuan.gl;

import java.nio.ByteBuffer;
import tangyuan.core.RenderPass.Stats;
import static org.lwjgl.opengl.GL15.*;

/** One contiguous append stream per bound geometry VBO. No allocation for all-hit draws. */
final class GeometryBatch {
    private static final int PAGE = 512 * 1024;
    private ByteBuffer data;
    private int base, hint;

    void begin(long required) {
        data = null;
        hint = (int) Math.min(PAGE, required);
    }

    ByteBuffer append(StagingArena.Slot slot, int offset, int bytes, Stats stats) {
        if (data != null && (data.remaining() < bytes || base + data.position() != offset)) {
            flush(stats);
        }
        if (data == null) {
            base = offset;
            int size = Math.max(hint, bytes);
            data = slot.reserve(size);
            data.limit(size);
        }
        return data;
    }

    void flush(Stats stats) {
        if (data == null) return;
        ByteBuffer page = data;
        data = null;
        page.flip();
        if (page.hasRemaining()) {
            glBufferSubData(GL_ARRAY_BUFFER, base, page);
            stats.geometryUploads++;
        }
    }
}
