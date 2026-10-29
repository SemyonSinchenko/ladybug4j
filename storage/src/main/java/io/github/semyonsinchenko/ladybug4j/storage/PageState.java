package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The per-page state word of the {@link BufferManager}, mirroring native {@code PageState}. One
 * {@code long} per file page, changed only by compare-and-set:
 *
 * <pre>
 * bits 62-63  state: EVICTED 0, LOADING 1, RESIDENT 2
 * bit  61     referenced (second chance)
 * bits 32-47  pin count
 * bits 0-31   frame index (RESIDENT; LOADING once a frame is assigned, else NO_FRAME)
 * </pre>
 *
 * <p>Stateless helpers; the word is the only state.
 */
final class PageState {

  static final int EVICTED = 0;
  static final int LOADING = 1;
  static final int RESIDENT = 2;

  /** The largest pin count one word holds. */
  static final int MAX_PINS = 0xFFFF;

  /** The frame field of a {@code LOADING} claim that holds no frame yet. */
  static final int NO_FRAME = -1;

  /** The word of a page that is not cached. */
  static final long EVICTED_WORD = 0L;

  private static final int STATE_SHIFT = 62;
  private static final long REFERENCED_BIT = 1L << 61;
  private static final int PIN_SHIFT = 32;
  private static final long PIN_ONE = 1L << PIN_SHIFT;
  private static final long PIN_MASK = (long) MAX_PINS << PIN_SHIFT;
  private static final long FRAME_MASK = 0xFFFF_FFFFL;

  private PageState() {}

  static int state(long word) {
    return (int) (word >>> STATE_SHIFT);
  }

  static boolean referenced(long word) {
    return (word & REFERENCED_BIT) != 0;
  }

  static int pinCount(long word) {
    return (int) ((word & PIN_MASK) >>> PIN_SHIFT);
  }

  static int frame(long word) {
    return (int) (word & FRAME_MASK);
  }

  /** A miss claim: {@code LOADING} with the loader's one pin and no frame yet. */
  static long loadingClaim() {
    return loadingInto(NO_FRAME);
  }

  /** A claimed load that holds {@code frame}: {@code LOADING} with the loader's one pin. */
  static long loadingInto(int frame) {
    return ((long) LOADING << STATE_SHIFT) | PIN_ONE | (frame & FRAME_MASK);
  }

  /** A freshly loaded page: {@code RESIDENT}, referenced, with the loader's one pin. */
  static long loaded(int frame) {
    return ((long) RESIDENT << STATE_SHIFT) | REFERENCED_BIT | PIN_ONE | (frame & FRAME_MASK);
  }

  /**
   * {@code word} with one more pin and the referenced bit set.
   *
   * @throws IllegalStateException if the pin count would overflow
   */
  static long pinned(long word, int pageIdx) {
    if (pinCount(word) == MAX_PINS) {
      throw new IllegalStateException(
          "page " + pageIdx + " pin count overflow: already " + MAX_PINS + " pins");
    }
    return (word + PIN_ONE) | REFERENCED_BIT;
  }

  /** {@code word} with one pin fewer; the caller checked that it holds a pin. */
  static long unpinned(long word) {
    return word - PIN_ONE;
  }

  /** {@code word} with the referenced bit cleared: the clock's second chance. */
  static long unreferenced(long word) {
    return word & ~REFERENCED_BIT;
  }
}
