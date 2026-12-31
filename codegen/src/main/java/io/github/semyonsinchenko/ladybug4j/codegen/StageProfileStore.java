package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The stage profile of one database, kept in its work directory: read once when the database opens,
 * as priors for the keys earlier processes measured, and written back at close and at most once per
 * {@link #SAVE_INTERVAL} from the compile thread, never from a query worker.
 *
 * <p>Profiles live under {@code <work directory>/stage-profiles/<scope>/profile}. The scope is 16
 * hex digits of the SHA-256 of every input that makes a profile's measurements comparable: the
 * emitters' versions and the kernel-body fingerprint (which every stage key also holds), the JDK
 * feature release, the CPU architecture and whether the Vector API is present. Another scope starts
 * empty; at most {@link #MAX_SCOPES} scope directories are kept, the least recently written removed
 * when a database opens.
 *
 * <p>A write merges with the file on disk, re-read just before: per key the larger interpreted
 * time, the wins on disk plus this process's wins since its last write, and the later use; it keeps
 * the {@link StageProfile#MAX_RECORDS} most recently used keys, writes a temporary file, forces it
 * to disk and renames it over the profile. Several processes may race; the last complete rename
 * wins and no reader sees a partial file. A rejected or unreadable profile is counted and ignored.
 * The first write failure is logged once and turns writing off for the database.
 *
 * <p>Without a work directory the store keeps nothing and writes nothing.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one database ({@code EXECUTION_GLOBAL}); thread-safe.
 */
final class StageProfileStore {

  /** The least time between two writes while the database is open. */
  static final Duration SAVE_INTERVAL = Duration.ofMinutes(1);

  /** Scope directories kept under the work directory's profile root. */
  static final int MAX_SCOPES = 8;

  /** The factor a key's interpreted time keeps per day since its last use. */
  static final double DAILY_DECAY = 0.5;

  /** The file name of a scope's profile. */
  static final String PROFILE = "profile";

  // A temporary file older than this belongs to a writer that died before its rename.
  private static final Duration STALE_TEMPORARY = Duration.ofHours(1);

  private static final Pattern SCOPE_NAME = Pattern.compile("[0-9a-f]{16}");
  private static final Pattern TEMPORARY_NAME = Pattern.compile("profile\\.[0-9a-f-]+\\.tmp");
  private static final System.Logger LOG = System.getLogger(StageProfileStore.class.getName());

  /** A store that keeps nothing and writes nothing. */
  static final StageProfileStore IN_MEMORY = new StageProfileStore(null, Clock.systemUTC());

  private final Path file;
  private final Clock clock;
  private final Map<String, StageProfile.Entry> priors = new HashMap<>();
  private int rejected;
  private int saves;
  private boolean writable;
  private long lastSaveMillis;

  private StageProfileStore(Path file, Clock clock) {
    this.file = file;
    this.clock = clock;
    this.writable = file != null;
    this.lastSaveMillis = clock.millis();
  }

  /**
   * The store under {@code root} (a work directory's {@code stage-profiles} directory) for this
   * engine's scope, its profile read; {@link #IN_MEMORY} for a {@code null} root. Never fails: a
   * directory that cannot be read or cleaned leaves the store empty.
   */
  static StageProfileStore open(Path root, Clock clock) {
    if (root == null) {
      return IN_MEMORY;
    }
    StageProfileStore store = new StageProfileStore(root.resolve(scope()).resolve(PROFILE), clock);
    removeOldScopes(root, scope());
    store.removeStaleTemporaries();
    List<StageProfile.Entry> entries = store.read();
    if (entries != null) {
      for (StageProfile.Entry entry : entries) {
        store.priors.put(entry.digest(), entry);
      }
    }
    return store;
  }

  /** This engine's scope: 16 hex digits naming the inputs that make measurements comparable. */
  static String scope() {
    String text =
        "emitter="
            + StageBytecodeEmitter.VERSION
            + " operatorEmitter="
            + OperatorStageEmitter.VERSION
            + " bodies="
            + KernelBodies.FINGERPRINT
            + " jdk="
            + Runtime.version().feature()
            + " arch="
            + System.getProperty("os.arch")
            + " vectorApi="
            + PlatformSupport.VECTOR_API;
    return sha256(text).substring(0, 16);
  }

  /** The profile file, or {@code null} without a work directory. */
  Path file() {
    return file;
  }

  /** The prior of {@code digest}, or {@code null} when no earlier process recorded it. */
  synchronized StageProfile.Entry prior(String digest) {
    return priors.get(digest);
  }

  /**
   * The interpreted time {@code entry} still carries today: its recorded time halved per day since
   * its last use.
   */
  long decayedNanos(StageProfile.Entry entry) {
    long days = Math.max(0, today() - entry.lastUseEpochDay());
    if (days >= 63) {
      return 0;
    }
    return (long) (entry.interpretedNanos() * Math.pow(DAILY_DECAY, days));
  }

  /** How many profile files were rejected as invalid or unreadable since the database opened. */
  synchronized int rejected() {
    return rejected;
  }

  /** How many profile writes completed since the database opened. */
  synchronized int saves() {
    return saves;
  }

  /** Whether a write is due: a work directory, writing still on, and the interval passed. */
  synchronized boolean due() {
    return writable && clock.millis() - lastSaveMillis >= SAVE_INTERVAL.toMillis();
  }

  /**
   * Merges {@code used}, this process's records of the keys it used, into the file on disk and
   * writes it; does nothing without a work directory, once writing failed, or with nothing used.
   */
  synchronized void save(List<StageProfile.Entry> used) {
    if (!writable || used.isEmpty()) {
      return;
    }
    lastSaveMillis = clock.millis();
    Map<String, StageProfile.Entry> merged = new HashMap<>();
    List<StageProfile.Entry> onDisk = read();
    if (onDisk != null) {
      for (StageProfile.Entry entry : onDisk) {
        merged.put(entry.digest(), entry);
      }
    }
    int day = today();
    for (StageProfile.Entry mine : used) {
      StageProfile.Entry disk = merged.get(mine.digest());
      merged.put(
          mine.digest(),
          disk == null
              ? new StageProfile.Entry(
                  mine.digest(),
                  mine.interpretedNanos(),
                  mine.generatedWins(),
                  mine.interpretedWins(),
                  day)
              : new StageProfile.Entry(
                  mine.digest(),
                  Math.max(decayedNanos(disk), mine.interpretedNanos()),
                  saturatedAdd(disk.generatedWins(), mine.generatedWins()),
                  saturatedAdd(disk.interpretedWins(), mine.interpretedWins()),
                  day));
    }
    List<StageProfile.Entry> kept = new ArrayList<>(merged.values());
    kept.sort(
        Comparator.comparingInt(StageProfile.Entry::lastUseEpochDay)
            .reversed()
            .thenComparing(StageProfile.Entry::digest));
    if (kept.size() > StageProfile.MAX_RECORDS) {
      kept = kept.subList(0, StageProfile.MAX_RECORDS);
    }
    write(StageProfile.encode(kept));
  }

  private void write(byte[] bytes) {
    Path temporary =
        file.resolveSibling(
            "profile."
                + ProcessHandle.current().pid()
                + "-"
                + HexFormat.of().toHexDigits(new SecureRandom().nextLong())
                + ".tmp");
    try {
      Files.createDirectories(file.getParent(), ownerOnly(true));
      try (FileChannel channel =
          FileChannel.open(
              temporary,
              Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
              ownerOnly(false))) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
          channel.write(buffer);
        }
        channel.force(true);
      }
      try {
        Files.move(
            temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException notAtomic) {
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
      }
      saves++;
    } catch (IOException | RuntimeException failure) {
      writable = false;
      LOG.log(
          System.Logger.Level.WARNING,
          "query statistics cannot be saved to " + file.getParent() + "; not saving them again",
          failure);
      try {
        Files.deleteIfExists(temporary);
      } catch (IOException ignored) {
        // The temporary file is removed as stale by a later open.
      }
    }
  }

  /** The profile's records, or {@code null} when there is no valid profile. */
  private List<StageProfile.Entry> read() {
    if (!Files.isRegularFile(file)) {
      return null;
    }
    try {
      if (Files.size(file) > StageProfile.MAX_FILE_BYTES) {
        rejected++;
        return null;
      }
      List<StageProfile.Entry> entries = StageProfile.decode(Files.readAllBytes(file));
      if (entries == null) {
        rejected++;
      }
      return entries;
    } catch (IOException unreadable) {
      rejected++;
      return null;
    }
  }

  private int today() {
    return (int) LocalDate.now(clock).toEpochDay();
  }

  private void removeStaleTemporaries() {
    Path directory = file.getParent();
    if (!Files.isDirectory(directory)) {
      return;
    }
    long cutoff = clock.millis() - STALE_TEMPORARY.toMillis();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
      for (Path entry : entries) {
        if (TEMPORARY_NAME.matcher(entry.getFileName().toString()).matches()
            && Files.getLastModifiedTime(entry).toMillis() < cutoff) {
          Files.deleteIfExists(entry);
        }
      }
    } catch (IOException ignored) {
      // A temporary file that cannot be removed now is tried again at the next open.
    }
  }

  /**
   * Removes the profiles of all but the {@link #MAX_SCOPES} most recently written scopes, never
   * {@code current}; only scope directories and the profile files inside them are touched.
   */
  private static void removeOldScopes(Path root, String current) {
    if (!Files.isDirectory(root)) {
      return;
    }
    List<Path> scopes = new ArrayList<>();
    Map<Path, FileTime> written = new HashMap<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
      for (Path entry : entries) {
        String name = entry.getFileName().toString();
        if (!name.equals(current)
            && SCOPE_NAME.matcher(name).matches()
            && Files.isDirectory(entry)) {
          scopes.add(entry);
          written.put(entry, Files.getLastModifiedTime(entry));
        }
      }
      scopes.sort(Comparator.comparing(written::get, Comparator.reverseOrder()));
      for (Path old : scopes.subList(Math.min(scopes.size(), MAX_SCOPES - 1), scopes.size())) {
        removeScope(old);
      }
    } catch (IOException ignored) {
      // Old scopes that cannot be listed or removed now are tried again at the next open.
    }
  }

  private static void removeScope(Path scope) throws IOException {
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(scope)) {
      for (Path entry : entries) {
        String name = entry.getFileName().toString();
        if (name.equals(PROFILE) || TEMPORARY_NAME.matcher(name).matches()) {
          Files.deleteIfExists(entry);
        }
      }
    }
    try {
      Files.deleteIfExists(scope);
    } catch (java.nio.file.DirectoryNotEmptyException foreign) {
      // A file the engine did not write stays, and so does its directory.
    }
  }

  private static FileAttribute<?>[] ownerOnly(boolean directory) {
    if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      return new FileAttribute<?>[0];
    }
    return new FileAttribute<?>[] {
      PosixFilePermissions.asFileAttribute(
          PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"))
    };
  }

  private static int saturatedAdd(int a, int b) {
    long sum = (long) a + b;
    return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
  }

  static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by every JDK", e);
    }
  }
}
