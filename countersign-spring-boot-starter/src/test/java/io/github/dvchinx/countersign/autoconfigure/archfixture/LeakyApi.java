package io.github.dvchinx.countersign.autoconfigure.archfixture;

import io.github.dvchinx.countersign.autoconfigure.archfixture.internal.InternalHelper;
import java.util.List;

/** Test fixture: an API type that exposes an internal type, which the public API rule must reject. */
public final class LeakyApi {

    /** Exposes the internal type inside a generic type. */
    public List<InternalHelper> helpers() {
        return List.of();
    }

    /** Uses the internal type where callers cannot see it, which is allowed. */
    private InternalHelper hidden() {
        return new InternalHelper();
    }
}
