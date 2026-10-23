package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * Native {@code IndexDefinitionType}: a builtin index shipped by the engine or an extension-owned
 * index.
 *
 * <p>Native counterpart: {@code src/include/storage/index/index.h}. Extension indexes remain
 * inspectable but are unavailable for lookup in stage 10.
 */
public enum IndexDefinitionType {
  BUILTIN(0),
  EXTENSION(1);

  private final int nativeCode;

  IndexDefinitionType(int nativeCode) {
    this.nativeCode = nativeCode;
  }

  /** The pinned native wire code. */
  public int nativeCode() {
    return nativeCode;
  }

  /** Resolves a native code, rejecting unknown values. */
  public static IndexDefinitionType fromNativeCode(int code) {
    return switch (code) {
      case 0 -> BUILTIN;
      case 1 -> EXTENSION;
      default -> throw new IllegalArgumentException("unknown index definition type code " + code);
    };
  }
}
