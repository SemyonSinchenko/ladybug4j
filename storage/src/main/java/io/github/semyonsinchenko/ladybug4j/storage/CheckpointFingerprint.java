package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The attribute part of a database file's checkpoint fingerprint: the {@link SourceVersion} its
 * byte source reports (identity, size and last-modification time), read from the location, so that
 * an object replaced at the location is seen. The header-page part is held by {@link PageFile},
 * which reads it through its one byte source.
 *
 * <p>A native {@code v0.22.1} checkpoint rewrites pages of the main file in place, and an
 * optimistic transaction write may extend it; either changes the modification time once the
 * baseline was taken at least the racy window after the file's last write, which {@link
 * #awaitStable} guarantees. Ladybug4j takes no lock and never touches the native checkpoint sidecar
 * files.
 *
 * <p>Lifetime: stateless ({@code IMMUTABLE_PLAN}).
 */
public final class CheckpointFingerprint {

  private CheckpointFingerprint() {}

  /** The racy window for a modification time with a sub-second part. */
  private static final long RACY_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

  /**
   * The racy window for a whole-second modification time, which suggests a filesystem with
   * second-granularity timestamps (2 s for FAT).
   */
  private static final long COARSE_RACY_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);

  private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);

  /** The racy window of a baseline with modification time {@code modifiedNanos}. */
  static long racyWindowNanos(long modifiedNanos) {
    return Math.floorMod(modifiedNanos, NANOS_PER_SECOND) == 0
        ? COARSE_RACY_WINDOW_NANOS
        : RACY_WINDOW_NANOS;
  }

  /**
   * The open-time version baseline of {@code location}: the version is read, and when the file was
   * modified within the racy window, open waits until the wall clock is a full window past the
   * modification time, at most one window, and reads them again. Every later write then stamps a
   * later modification time. The wait parks without ending on an interrupt; the interrupt status is
   * kept.
   *
   * @param racyWait runs once when the baseline is racy, before the wait; a test seam that does
   *     nothing in production
   * @throws DatabaseChangedException when the attributes changed during the wait
   * @throws FormatException when the file does not exist or its attributes cannot be read
   */
  static SourceVersion awaitStable(ByteSourceProvider bytes, String location, Runnable racyWait) {
    SourceVersion first = readForOpen(bytes, location);
    long window = racyWindowNanos(first.modifiedNanos());
    long stableAt = first.modifiedNanos() + window;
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
    SourceVersion second = readForOpen(bytes, location);
    if (!first.equals(second)) {
      throw new DatabaseChangedException(location, differences(first, second));
    }
    return second;
  }

  private static SourceVersion readForOpen(ByteSourceProvider bytes, String location) {
    try {
      return bytes.version(location);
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

  /** The attribute components in which {@code current} differs from {@code baseline}. */
  static EnumSet<DatabaseChangedException.Component> differences(
      SourceVersion baseline, SourceVersion current) {
    EnumSet<DatabaseChangedException.Component> changed =
        EnumSet.noneOf(DatabaseChangedException.Component.class);
    if (!Objects.equals(baseline.identity(), current.identity())) {
      changed.add(DatabaseChangedException.Component.IDENTITY);
    }
    if (baseline.sizeBytes() != current.sizeBytes()) {
      changed.add(DatabaseChangedException.Component.SIZE);
    }
    if (baseline.modifiedNanos() != current.modifiedNanos()) {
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

    private final String location;
    private final Set<Component> components;
    private final boolean firstDetection;

    DatabaseChangedException(String location, Set<Component> components) {
      this(location, components, true);
    }

    private DatabaseChangedException(String location, Set<Component> components, boolean first) {
      super(message(location, components, first));
      this.location = location;
      this.components = Set.copyOf(components);
      this.firstDetection = first;
    }

    private static String message(String location, Set<Component> components, boolean first) {
      StringBuilder message =
          new StringBuilder(DIAGNOSTIC).append(": database file ").append(location);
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
      return new DatabaseChangedException(location, components, false);
    }

    /** The database file's location, as it was opened. */
    public String location() {
      return location;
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
