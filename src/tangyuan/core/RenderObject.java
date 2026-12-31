package tangyuan.core;

import java.util.Objects;

/** Stable material binding. Dynamic pose, tint and light are supplied per submission. */
public record RenderObject<K>(MeshHandle geometry,K material) {
    public RenderObject {
        Objects.requireNonNull(geometry);
        Objects.requireNonNull(material);
    }
}
