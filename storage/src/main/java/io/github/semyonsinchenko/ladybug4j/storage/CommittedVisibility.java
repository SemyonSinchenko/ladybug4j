package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VectorVersionMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VersionInfoMetadata;
import java.util.List;

/**
 * Committed visibility of one checkpointed chunked group, computed from its version records before
 * any column decode, mirroring native {@code VersionInfo::getSelVectorToScan} for a clean read-only
 * file scanned at the latest committed snapshot.
 *
 * <p>Native insertion statuses on disk are only {@code NO_INSERTED} (0) and {@code ALWAYS_INSERTED}
 * (2); {@code CHECK_VERSION} (1) never serializes with a version array, so a checkpoint carrying
 * one cannot be evaluated and fails deterministically. Deletion statuses are {@code NO_DELETED} (0)
 * and {@code CHECK_VERSION} (1); a checked deletion deletes a row exactly when its version is a
 * committed transaction stamp rather than {@code INVALID_TRANSACTION}, because every stored stamp
 * is already committed at the snapshot this class evaluates. Untracked vectors (absent records) are
 * fully visible.
 *
 * <p>Transaction-local rows, update overlays, and visibility requiring WAL replay stay stable
 * placeholders: they require state a clean file does not carry.
 *
 * <p>Lifetime: immutable metadata derived from one decoded chunked group ({@code IMMUTABLE_PLAN}).
 */
public final class CommittedVisibility {

  /** Native {@code INVALID_TRANSACTION}: all bits set. */
  public static final long INVALID_TRANSACTION = -1L;

  private static final int INSERTION_NONE = 0;
  private static final int INSERTION_CHECK_VERSION = 1;
  private static final int INSERTION_ALWAYS = 2;
  private static final int DELETION_NONE = 0;
  private static final int DELETION_CHECK_VERSION = 1;

  /** The fully visible visibility of a chunked group without version info. */
  public static final CommittedVisibility FULLY_VISIBLE = new CommittedVisibility(List.of());

  private final List<VectorVersionMetadata> vectors;

  private CommittedVisibility(List<VectorVersionMetadata> vectors) {
    this.vectors = vectors;
  }

  /**
   * Derives the visibility of one decoded chunked group; {@code null} metadata or an empty vector
   * list means fully visible. Unknown status codes and unevaluable insertion records fail before
   * any page is read.
   */
  public static CommittedVisibility from(VersionInfoMetadata metadata) {
    if (metadata == null || metadata.vectorCount() == 0) {
      return FULLY_VISIBLE;
    }
    List<VectorVersionMetadata> vectors = metadata.vectors();
    for (int i = 0; i < vectors.size(); i++) {
      VectorVersionMetadata vector = vectors.get(i);
      if (vector == null) {
        continue;
      }
      String location = vector.sourceLocation();
      if (vector.insertionStatusCode() == INSERTION_CHECK_VERSION) {
        throw new UnsupportedFeatureException(
            StorageContracts.COMMITTED_VISIBILITY,
            location
                + ": checkpointed CHECK_VERSION insertion status carries no version array and "
                + "cannot be evaluated on a clean read-only file");
      }
      if (vector.insertionStatusCode() != INSERTION_NONE
          && vector.insertionStatusCode() != INSERTION_ALWAYS) {
        throw new FormatException(
            location + ": unknown insertion status " + vector.insertionStatusCode());
      }
      if (vector.deletionStatusCode() != DELETION_NONE
          && vector.deletionStatusCode() != DELETION_CHECK_VERSION) {
        throw new FormatException(
            location + ": unknown deletion status " + vector.deletionStatusCode());
      }
      if (vector.deletionStatusCode() == DELETION_CHECK_VERSION
          && vector.sameDeletionVersion() == null) {
        throw new FormatException(
            location + ": CHECK_VERSION deletion status without a deletion version");
      }
    }
    return new CommittedVisibility(vectors);
  }

  /** Whether any tracked vector may hide a row. */
  public boolean tracksAnyRow() {
    return !vectors.isEmpty();
  }

  /** Whether the row at absolute chunked-group position {@code row} is visible. */
  public boolean isVisible(long row) {
    int vectorIdx = (int) (row >> 11); // row / DEFAULT_VECTOR_CAPACITY
    if (vectorIdx >= vectors.size()) {
      return true;
    }
    VectorVersionMetadata vector = vectors.get(vectorIdx);
    if (vector == null) {
      return true;
    }
    if (vector.insertionStatusCode() == INSERTION_NONE) {
      return false;
    }
    if (vector.deletionStatusCode() == DELETION_NONE) {
      return true;
    }
    int rowInVector = (int) (row & 2047);
    if (vector.sameDeletionVersion() != null
        && vector.sameDeletionVersion() != INVALID_TRANSACTION) {
      return false;
    }
    if (vector.hasDeletions() && vector.deletedVersions() != null) {
      return vector.deletedVersionAt(rowInVector) == INVALID_TRANSACTION;
    }
    return true;
  }

  /**
   * Appends the visible chunked-group positions of {@code [startRow, startRow + numRows)} to {@code
   * out} in ascending order and returns how many were appended. Positions are absolute inside the
   * chunked group, so decoders and offset synthesis address the group directly. The caller owns the
   * buffer and sized it for at least {@code numRows} entries.
   */
  public int visiblePositions(long startRow, int numRows, int[] out) {
    int count = 0;
    if (!tracksAnyRow()) {
      for (int i = 0; i < numRows; i++) {
        out[count++] = (int) (startRow + i);
      }
      return count;
    }
    for (int i = 0; i < numRows; i++) {
      if (isVisible(startRow + i)) {
        out[count++] = (int) (startRow + i);
      }
    }
    return count;
  }
}
