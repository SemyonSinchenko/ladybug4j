package io.github.semyonsinchenko.ladybug4j.function.string;

/** Conservative byte-encoding knowledge used only to select safe string-kernel paths. */
public enum StringEncodingFact {
  ASCII,
  VALID_UTF8_NON_ASCII,
  UNKNOWN;

  /** Only confirmed ASCII data may enter an ASCII-specialized kernel. */
  public boolean permitsAsciiFastPath() {
    return this == ASCII;
  }
}
