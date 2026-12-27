package io.github.semyonsinchenko.ladybug4j.storage.model;

/**
 * The honestly disclosed access path of one index read.
 *
 * <p>{@link #NATIVE} means the result came from validated v0.22.1 native index pages; {@link
 * #REBUILT} means this process built an in-memory index from committed node scans; {@link #SCAN}
 * means no index served the request and the caller must use a table scan.
 */
public enum IndexAccessMode {
  NATIVE,
  REBUILT,
  SCAN
}
