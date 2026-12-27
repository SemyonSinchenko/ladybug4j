package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;

/**
 * A persisted directional CSR collection of one inner relationship table, mirroring native {@code
 * RelDataDirection}.
 *
 * <p>{@link #FWD} stores adjacency from the source node table to the destination node table and
 * {@link #BWD} stores the reverse collection from the destination back to the source. The two
 * collections are independent even for a self-relationship, and a table materializes only the
 * directions its catalog {@code STORAGE_DIRECTION} declares.
 *
 * <p>Lifetime: immutable enum value ({@code IMMUTABLE_PLAN}).
 */
public enum RelDirection {
  /** Source-to-destination CSR collection (native code 0). */
  FWD(0),
  /** Destination-to-source CSR collection (native code 1). */
  BWD(1);

  private final int code;

  RelDirection(int code) {
    this.code = code;
  }

  /** The native {@code RelDataDirection} code. */
  public int code() {
    return code;
  }

  /** The opposite stored collection. */
  public RelDirection opposite() {
    return this == FWD ? BWD : FWD;
  }

  /**
   * The node table a scan of this direction is bound by: the source for {@link #FWD}, the
   * destination for {@link #BWD}.
   */
  public long boundTableId(long srcTableId, long dstTableId) {
    return this == FWD ? srcTableId : dstTableId;
  }

  /**
   * The neighbor node table this direction emits: the destination for {@link #FWD}, the source for
   * {@link #BWD}.
   */
  public long neighborTableId(long srcTableId, long dstTableId) {
    return this == FWD ? dstTableId : srcTableId;
  }

  /**
   * The stored directions a catalog relationship group materializes. Scan-function/foreign groups
   * build no {@code RelTableData} and therefore store nothing; a non-native storage format is not
   * the CSR layout and is rejected before any page read.
   */
  public static java.util.List<RelDirection> storedDirections(
      CatalogEntry.RelGroupPayload payload) {
    if (payload.hasScanFunction() || payload.storageFormatCode() != 0) {
      return java.util.List.of();
    }
    return switch (payload.storageDirectionCode()) {
      case 0 -> java.util.List.of(FWD);
      case 1 -> java.util.List.of(BWD);
      case 2 -> java.util.List.of(FWD, BWD);
      default ->
          throw new io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException(
              "relationship group declares unknown storage direction code "
                  + payload.storageDirectionCode());
    };
  }

  /** Parses a native direction code ({@code 0} or {@code 1}). */
  public static RelDirection fromCode(int code) {
    return switch (code) {
      case 0 -> FWD;
      case 1 -> BWD;
      default ->
          throw new io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException(
              "unknown relationship direction code " + code);
    };
  }

  /** The stable lowercase rendering used by diagnostics and the inspector. */
  public String lowerName() {
    return this == FWD ? "fwd" : "bwd";
  }
}
