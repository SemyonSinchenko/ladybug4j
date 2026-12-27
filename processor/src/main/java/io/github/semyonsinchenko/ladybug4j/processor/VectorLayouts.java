package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.processor.result.RetainedChunks;
import java.util.List;

/** The execution vector layout of a logical type, matching the storage decoders' layouts. */
public final class VectorLayouts {

  private VectorLayouts() {}

  /**
   * The layout of a complete type: the structural layout of a query-admitted {@code LIST}, {@code
   * ARRAY}, {@code STRUCT}, {@code MAP}, {@code UNION}, graph value, graph list or path, the scalar
   * layout of a bare scalar, or an unsupported layout naming the type when queries cannot hold it.
   */
  public static VectorLayout of(LogicalType type) {
    if (type.extraTypeInfo() != LogicalType.None.NONE) {
      return TypeAdmission.isQueryAdmitted(type)
          ? NestedVectors.layoutOf(type)
          : VectorLayout.unsupported(type.toString());
    }
    return of(type.id());
  }

  /**
   * The layout of {@code expression}'s values: {@link #of(LogicalType)}, except that the internal
   * ID of an expression that may be null (an optional match's null extension) carries a validity
   * bitmap.
   */
  public static VectorLayout of(BoundExpression expression) {
    VectorLayout layout = of(expression.type());
    return expression.nullable()
            && layout.form() == VectorLayout.Form.INTERNAL_ID
            && !layout.nullable()
        ? VectorLayout.internalId(true)
        : layout;
  }

  /** The layout, or an unsupported layout naming the type when execution cannot hold it. */
  public static VectorLayout of(LogicalTypeId type) {
    if (type.physicalType() == null) {
      return VectorLayout.unsupported(type.name());
    }
    VectorLayout layout = VectorLayout.forPhysicalType(type.physicalType());
    return layout.form() == VectorLayout.Form.UNSUPPORTED
        ? VectorLayout.unsupported(type.name())
        : layout;
  }

  /**
   * Allocates one vector per layout into slots {@code [0, layouts.size())} of {@code chunk}, which
   * then owns them, through {@link ValueVector#allocateAll}, so their validity bitmaps can share
   * one owner. A vector the chunk rejects is closed before the failure propagates, together with
   * every vector not yet installed, so none outlives its operator unowned.
   */
  public static ValueVector[] install(
      DataChunk chunk, List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope) {
    ValueVector[] vectors =
        ValueVector.allocateAll(layouts, chunk.capacity(), chunk.state(), governor, scope);
    for (int slot = 0; slot < vectors.length; slot++) {
      try {
        chunk.setVector(slot, vectors[slot]);
      } catch (RuntimeException | Error failure) {
        for (int rest = slot; rest < vectors.length; rest++) {
          vectors[rest].close();
        }
        throw failure;
      }
    }
    return vectors;
  }

  /**
   * {@link #install} for a chunk that may be statement-retained: every slot {@code [0,
   * layouts.size())}.
   */
  public static ValueVector[] install(
      DataChunk chunk, List<VectorLayout> layouts, WorkerContext worker) {
    int[] slots = new int[layouts.size()];
    for (int i = 0; i < slots.length; i++) {
      slots[i] = i;
    }
    return installAt(chunk, slots, layouts, worker);
  }

  /**
   * Installs one vector per layout into {@code slots} of {@code chunk}. A chunk of the worker's
   * retained set that came back from an earlier execution already holds vectors of these layouts in
   * these slots, reset with the chunk; they are returned instead of allocated. A retained chunk
   * still empty gets vectors reserved under its own governor, with their UTF-8 data presized, or,
   * when that governor denies them, under the execution's, which keeps the set from being retained.
   * Every vector of a retained chunk grows through the execution's governor. Any other chunk gets
   * per-execution vectors as {@link #install(DataChunk, List, MemoryGovernor, MemoryScope)} does.
   */
  public static ValueVector[] installAt(
      DataChunk chunk, int[] slots, List<VectorLayout> layouts, WorkerContext worker) {
    RetainedChunks cache = worker.execution().retainedChunks();
    MemoryGovernor own = chunk.state().governor();
    boolean retained = cache != null && own == cache.governor();
    if (retained) {
      ValueVector[] existing = existing(chunk, slots, layouts);
      if (existing != null) {
        for (ValueVector vector : existing) {
          vector.growThrough(worker.governor());
        }
        return existing;
      }
    }
    ValueVector[] vectors;
    if (retained) {
      try {
        vectors =
            ValueVector.allocateAll(
                layouts, chunk.capacity(), chunk.state(), own, chunk.state().scope());
        for (ValueVector vector : vectors) {
          try {
            vector.presizeUtf8Data(RetainedChunks.UTF8_PRESIZE_BYTES);
          } catch (MemoryLimitExceededException denied) {
            // The first string appended allocates through the execution's governor instead.
          }
        }
      } catch (MemoryLimitExceededException denied) {
        vectors =
            ValueVector.allocateAll(
                layouts, chunk.capacity(), chunk.state(), worker.governor(), worker.scope());
      }
      for (ValueVector vector : vectors) {
        vector.growThrough(worker.governor());
      }
    } else {
      vectors =
          ValueVector.allocateAll(
              layouts, chunk.capacity(), chunk.state(), worker.governor(), worker.scope());
    }
    for (int i = 0; i < vectors.length; i++) {
      try {
        chunk.setVector(slots[i], vectors[i]);
      } catch (RuntimeException | Error failure) {
        for (int rest = i; rest < vectors.length; rest++) {
          vectors[rest].close();
        }
        throw failure;
      }
    }
    return vectors;
  }

  /** The vectors {@code chunk} already holds in {@code slots} with {@code layouts}, or null. */
  private static ValueVector[] existing(DataChunk chunk, int[] slots, List<VectorLayout> layouts) {
    ValueVector[] vectors = new ValueVector[slots.length];
    for (int i = 0; i < slots.length; i++) {
      if (slots[i] >= chunk.vectorSlots()) {
        return null;
      }
      ValueVector vector = chunk.vector(slots[i]);
      if (vector == null || !vector.layout().equals(layouts.get(i))) {
        return null;
      }
      vectors[i] = vector;
    }
    return vectors;
  }
}
