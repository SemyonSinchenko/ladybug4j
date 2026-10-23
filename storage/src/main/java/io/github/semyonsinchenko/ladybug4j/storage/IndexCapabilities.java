package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The two independent native-index capability gates. A gate is open only after the loader's
 * complete fixture matrix passes; while closed, the corresponding native pages are never read.
 *
 * <p>Tests construct explicit gate combinations through the package-private constructor, so both
 * the closed-gate no-page-read path and the open-gate fatal-corruption path stay covered even when
 * the shipped defaults are open.
 */
final class IndexCapabilities {

  /** F2-HASH claim switch; updated only when the hash fixture matrix passes. */
  static final boolean NATIVE_HASH = true;

  /** F2-ART claim switch; updated only when the ART fixture matrix passes. */
  static final boolean NATIVE_ART = true;

  static final IndexCapabilities DEFAULTS = new IndexCapabilities(NATIVE_HASH, NATIVE_ART);
  static final IndexCapabilities CLOSED = new IndexCapabilities(false, false);
  static final IndexCapabilities OPEN = new IndexCapabilities(true, true);

  private final boolean nativeHash;
  private final boolean nativeArt;

  IndexCapabilities(boolean nativeHash, boolean nativeArt) {
    this.nativeHash = nativeHash;
    this.nativeArt = nativeArt;
  }

  boolean nativeHash() {
    return nativeHash;
  }

  boolean nativeArt() {
    return nativeArt;
  }

  static IndexCapabilities defaults() {
    return DEFAULTS;
  }
}
