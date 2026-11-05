package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;

/**
 * The semi masks one mask target reads, one per node table it scans or reaches, resolved once per
 * execution when the target's pipeline starts, after every masker naming it was finalized (design
 * D13). A table no masker names has no mask. When several maskers name one table, the target reads
 * their union, as native maskers all write into the target's single mask; the union's words are
 * governor-accounted and released when the bindings close.
 *
 * <p>Lifetime: one execution of the target's pipeline ({@code EXECUTION_GLOBAL}); scan states
 * borrow the masks read-only.
 */
final class MaskBindings implements OperatorSharedState, AutoCloseable {

  /** The bindings of a target without maskers. */
  static final MaskBindings NONE = new MaskBindings(new SemiMask[0], null, 0);

  private final SemiMask[] masks;
  private final MemoryGovernor governor;
  private long accountedBytes;

  private MaskBindings(SemiMask[] masks, MemoryGovernor governor, long accountedBytes) {
    this.masks = masks;
    this.governor = governor;
    this.accountedBytes = accountedBytes;
  }

  /**
   * Resolves the mask of each of {@code tableIds} from the maskers {@code maskerIds}.
   *
   * @throws IllegalStateException if a masker was not finalized yet
   */
  static MaskBindings resolve(ExecutionContext context, int[] maskerIds, long[] tableIds) {
    if (maskerIds.length == 0) {
      return NONE;
    }
    SemiMask[] masks = new SemiMask[tableIds.length];
    MemoryGovernor governor = context.governor();
    long accounted = 0;
    try {
      for (int t = 0; t < tableIds.length; t++) {
        SemiMask mask = null;
        boolean owned = false;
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
          if (!owned) {
            long bytes = mask.byteSize();
            governor.reserve(bytes);
            SemiMask union;
            try {
              union = SemiMask.create(mask.getMaxOffset());
            } catch (RuntimeException | Error failure) {
              governor.abandonReservation(bytes);
              throw failure;
            }
            governor.commitReservation(bytes);
            accounted += bytes;
            union.union(mask);
            union.enable();
            mask = union;
            owned = true;
          }
          mask.union(merged);
        }
        masks[t] = mask;
      }
    } catch (RuntimeException | Error failure) {
      governor.releaseAllocation(accounted);
      throw failure;
    }
    return new MaskBindings(masks, governor, accounted);
  }

  /** The mask of the target's table at {@code tableIndex}, or null. */
  SemiMask mask(int tableIndex) {
    return tableIndex < masks.length ? masks[tableIndex] : null;
  }

  /** The number of tables this binding covers. */
  int maskCount() {
    return masks.length;
  }

  @Override
  public void close() {
    if (accountedBytes > 0) {
      governor.releaseAllocation(accountedBytes);
      accountedBytes = 0;
    }
  }
}
