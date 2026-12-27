package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * An append-only store of nested values of one layout, the out-of-line elements of a {@code
 * COLLECT} over nodes, relationships, structs or lists. A {@code COLLECT} entry's state links the
 * rows of its elements ({@link CollectLists}); a row stays valid for the store's lifetime, also
 * when the store is spilled and restored with its run.
 *
 * <p>Lifetime and threading: owned by the operator state that also owns the entries pointing into
 * it; written by one thread at a time (the worker while it aggregates, then the merging thread).
 */
public interface ElementStore {

  /** Appends row {@code position} of {@code values}, a valid value, and returns its store row. */
  long appendElement(VectorView values, int position);

  /**
   * Appends a copy of row {@code row} of {@code source}, a store of this layout; returns its row.
   */
  long copyElement(ElementStore source, long row);

  /**
   * A view whose row {@code r} is store row {@code r}, valid until the next append. Borrowed: never
   * retain it.
   */
  VectorView elementView();
}
