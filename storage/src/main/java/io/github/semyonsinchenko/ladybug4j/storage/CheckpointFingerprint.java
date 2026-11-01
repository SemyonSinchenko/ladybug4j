package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The attribute part of a database file's checkpoint fingerprint: identity (device and inode,
 * through the file key), size, and last-modification time, read from the path so that a file
 * renamed over the path is seen. The header-page part is held by {@link PageFile}, which reads it
 * through its one descriptor.
 *
 * <p>A native {@code v0.22.1} checkpoint rewrites pages of the main file in place, and an
 * optimistic transaction write may extend it; either changes the modification time once the
 * baseline was taken at least the racy window after the file's last write, which {@link
 * #awaitStable} guarantees. Ladybug4j takes no lock and never touches the native checkpoint sidecar
 * files.
 *
 * <p>Lifetime: an immutable value ({@code IMMUTABLE_PLAN}).
 */
public record CheckpointFingerprint(Object fileKey, long sizeBytes, long modifiedNanos) {

  /** The racy window for a modification time with a sub-second part. */
  private static final long RACY_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

  /**
   * The racy window for a whole-second modification time, which suggests a filesystem with
   * second-granularity timestamps (2 s for FAT).
   */
  private static final long COARSE_RACY_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);

  private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);

  /**
   * Reads the fingerprint attributes of {@code path}.
   *
   * @throws NoSuchFileException when nothing exists at the path
   * @throws IOException when the attributes cannot be read
   */
  public static CheckpointFingerprint read(Path path) throws IOException {
    BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
    return new CheckpointFingerprint(
        attributes.fileKey(),
        attributes.size(),
        attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS));
  }

  /** The racy window of a baseline with modification time {@code modifiedNanos}. */
  static long racyWindowNanos(long modifiedNanos) {
    return Math.floorMod(modifiedNanos, NANOS_PER_SECOND) == 0
        ? COARSE_RACY_WINDOW_NANOS
        : RACY_WINDOW_NANOS;
  }

  /**
   * The open-time attribute baseline of {@code path}: the attributes are read, and when the file
   * was modified within the racy window, open waits until the wall clock is a full window past the
   * modification time, at most one window, and reads them again. Every later write then stamps a
   * later modification time. The wait parks without ending on an interrupt; the interrupt status is
   * kept.
   *
   * @param racyWait runs once when the baseline is racy, before the wait; a test seam that does
   *     nothing in production
   * @throws DatabaseChangedException when the attributes changed during the wait
   * @throws FormatException when the file does not exist or its attributes cannot be read
   */
  static CheckpointFingerprint awaitStable(Path path, Runnable racyWait) {
    CheckpointFingerprint first = readForOpen(path);
    long window = racyWindowNanos(first.modifiedNanos);
    long stableAt = first.modifiedNanos + window;
    if (wallClockNanos() >= stableAt) {
      return first;
    }
    racyWait.run();
    long deadline = System.nanoTime() + window;
    boolean interrupted = false;
    try {
      while (true) {
        long untilStable = stableAt - wallClockNanos();
        long untilDeadline = deadline - System.nanoTime();
        long wait = Math.min(untilStable, untilDeadline);
        if (wait <= 0) {
          break;
        }
        LockSupport.parkNanos(wait);
        if (Thread.interrupted()) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    CheckpointFingerprint second = readForOpen(path);
    if (!first.equals(second)) {
      throw new DatabaseChangedException(path, first.differences(second));
    }
    return second;
  }

  private static CheckpointFingerprint readForOpen(Path path) {
    try {
      return read(path);
    } catch (NoSuchFileException e) {
      throw new FormatException("database file does not exist", e);
    } catch (IOException e) {
      throw new FormatException("database file attributes cannot be read", e);
    }
  }

  /** The wall clock in nanoseconds since the epoch, comparable with modification times. */
  static long wallClockNanos() {
    Instant now = Instant.now();
    return now.getEpochSecond() * NANOS_PER_SECOND + now.getNano();
  }

  /** The attribute components in which {@code current} differs from this baseline. */
  EnumSet<DatabaseChangedException.Component> differences(CheckpointFingerprint current) {
    EnumSet<DatabaseChangedException.Component> changed =
        EnumSet.noneOf(DatabaseChangedException.Component.class);
    if (!Objects.equals(fileKey, current.fileKey)) {
      changed.add(DatabaseChangedException.Component.IDENTITY);
    }
    if (sizeBytes != current.sizeBytes) {
      changed.add(DatabaseChangedException.Component.SIZE);
    }
    if (modifiedNanos != current.modifiedNanos) {
      changed.add(DatabaseChangedException.Component.MODIFIED_TIME);
    }
    return changed;
  }

  /**
   * The stable failure {@value #DIAGNOSTIC}: the database file changed since open, so no result
   * built from it may be published. It names the file and every changed component. It is not a
   * {@link FormatException}: nothing says the bytes are malformed, so an index slot whose load
   * failed this way stays retryable, and the retry then fails on the stale state.
   */
  public static final class DatabaseChangedException extends RuntimeException {

    /** The stable diagnostic of a database file that changed since open. */
    public static final String DIAGNOSTIC = "LBJ-storage-database-changed";

    /** One component of the checkpoint fingerprint. */
    public enum Component {
      IDENTITY,
      SIZE,
      MODIFIED_TIME,
      HEADER
    }

    private final Path path;
    private final Set<Component> components;
    private final boolean firstDetection;

    DatabaseChangedException(Path path, Set<Component> components) {
      this(path, components, true);
    }

    private DatabaseChangedException(Path path, Set<Component> components, boolean first) {
      super(message(path, components, first));
      this.path = path;
      this.components = Set.copyOf(components);
      this.firstDetection = first;
    }

    private static String message(Path path, Set<Component> components, boolean first) {
      StringBuilder message = new StringBuilder(DIAGNOSTIC).append(": database file ").append(path);
      message.append(first ? " changed since it was opened" : " changed earlier and is stale");
      message.append(" (changed: ");
      boolean separator = false;
      for (Component component : Component.values()) {
        if (components.contains(component)) {
          if (separator) {
            message.append(", ");
          }
          message.append(component.name().toLowerCase(Locale.ROOT).replace('_', ' '));
          separator = true;
        }
      }
      return message.append("); results would mix checkpoints, so reopen the database").toString();
    }

    /** The same change, reported again by a later check of a stale database. */
    DatabaseChangedException repeated() {
      return new DatabaseChangedException(path, components, false);
    }

    /** The database file. */
    public Path path() {
      return path;
    }

    /** The fingerprint components that differ from the open-time baseline. */
    public Set<Component> components() {
      return components;
    }

    /**
     * Whether this failure is the check that found the change; {@code false} when it reports a
     * database already stale.
     */
    public boolean firstDetection() {
      return firstDetection;
    }

    /** The stable diagnostic ID. */
    public String diagnosticId() {
      return DIAGNOSTIC;
    }
  }
}
