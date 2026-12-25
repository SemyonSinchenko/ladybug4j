package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;

/**
 * The semi masks one mask target reads, one per node table it scans or reaches, resolved once per
 * execution when the target's pipeline starts, after every masker naming it was finalized. A table
 * no masker names has no mask. When several maskers name one table, the target reads their union,
 * as native maskers all write into the target's single mask; the union's words are governed
 * off-heap scratch in the query scope, closed when the bindings close.
 *
 * <p>Lifetime: one execution of the target's pipeline ({@code EXECUTION_GLOBAL}); scan states
 * borrow the masks read-only.
 */
public final class MaskBindings implements OperatorSharedState, AutoCloseable {

  /** The bindings of a target without maskers. */
  public static final MaskBindings NONE = new MaskBindings(new SemiMask[0], new boolean[0]);

  private final SemiMask[] masks;
  // Whether this binding created the mask at the same index (a union), so it closes it.
  private final boolean[] owned;

  private MaskBindings(SemiMask[] masks, boolean[] owned) {
    this.masks = masks;
    this.owned = owned;
  }

  /** Bindings that borrow {@code masks}, the mask of each table index, without closing them. */
  public static MaskBindings borrowing(SemiMask... masks) {
    return new MaskBindings(masks.clone(), new boolean[masks.length]);
  }

  /**
   * Resolves the mask of each of {@code tableIds} from the maskers {@code maskerIds}.
   *
   * @throws IllegalStateException if a masker was not finalized yet
   */
  public static MaskBindings resolve(ExecutionContext context, int[] maskerIds, long[] tableIds) {
    if (maskerIds.length == 0) {
      return NONE;
    }
    SemiMask[] masks = new SemiMask[tableIds.length];
    boolean[] owned = new boolean[tableIds.length];
    MemoryGovernor governor = context.governor();
    try {
      for (int t = 0; t < tableIds.length; t++) {
        SemiMask mask = null;
        for (int maskerId : maskerIds) {
          SemiMasker.Masks masker = (SemiMasker.Masks) context.sharedState(maskerId);
          SemiMask merged = masker.merged(tableIds[t]);
          if (merged == null) {
            continue;
          }
          if (mask == null) {
            mask = merged;
            continue;
          }
          if (!owned[t]) {
            SemiMask union = SemiMask.create(mask.getMaxOffset(), governor, context.queryScope());
            masks[t] = union;
            owned[t] = true;
            union.union(mask);
            union.enable();
            mask = union;
          }
          mask.union(merged);
        }
        masks[t] = mask;
      }
    } catch (RuntimeException | Error failure) {
      new MaskBindings(masks, owned).close();
      throw failure;
    }
    return new MaskBindings(masks, owned);
  }

  /** The mask of the target's table at {@code tableIndex}, or null. */
  public SemiMask mask(int tableIndex) {
    return tableIndex < masks.length ? masks[tableIndex] : null;
  }

  /** The number of tables this binding covers. */
  public int maskCount() {
    return masks.length;
  }

  @Override
  public void close() {
    for (int t = 0; t < masks.length; t++) {
      if (owned[t] && masks[t] != null) {
        masks[t].close();
        owned[t] = false;
      }
    }
  }
}
