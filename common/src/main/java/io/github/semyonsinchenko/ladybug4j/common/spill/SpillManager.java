package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The spill root of one open database: its own owner directory under the configured spill
 * directory, locked for the database's lifetime, one {@link SpillDirectory} per execution inside
 * it, and the spill space every file draws from (the quota and the file store's usable space).
 *
 * <p>Owner directories are named {@code ladybug4j-spill-<pid>-<random>}, a pattern no Ladybug
 * database file or directory has. At open, every owner directory of another process whose {@code
 * owner.lock} nobody holds is stale, left by a process that ended, and is removed; a held lock
 * means a live database and its directory is left alone. Directories of this process are never
 * probed: closing a probe channel would drop this process's own POSIX lock on that file, so they
 * are left to the databases that created them.
 *
 * <p>Lifetime: created when the database opens and closed when it closes ({@code EXECUTION_GLOBAL}
 * across the database's executions); {@link #close()} removes the owner directory with every file
 * left in it and releases the lock. Thread-safe.
 */
public final class SpillManager implements SpillSpace, AutoCloseable {

  static final String OWNER_PREFIX = "ladybug4j-spill-";
  static final String LOCK_FILE = "owner.lock";

  private final SpillOptions options;
  private final Path ownerDirectory;
  private final FileChannel lockChannel;
  private final FileLock lock;
  private final FileStore store;
  private final AtomicLong usedBytes = new AtomicLong();
  private final AtomicLong highWaterBytes = new AtomicLong();
  private volatile boolean closed;

  private SpillManager(
      SpillOptions options,
      Path ownerDirectory,
      FileChannel lockChannel,
      FileLock lock,
      FileStore store) {
    this.options = options;
    this.ownerDirectory = ownerDirectory;
    this.lockChannel = lockChannel;
    this.lock = lock;
    this.store = store;
  }

  /**
   * Checks the configured spill directory, creates it when missing, removes stale owner
   * directories, and creates and locks this database's owner directory. With spilling off it
   * returns a manager that refuses every execution directory and touches no file.
   *
   * @throws InvalidSpillOptionsException if the directory names a regular file or cannot be created
   *     or written; nothing is created then
   */
  public static SpillManager open(SpillOptions options) {
    if (!options.enabled()) {
      return new SpillManager(options, null, null, null, null);
    }
    Path root = options.directory().toAbsolutePath().normalize();
    if (Files.exists(root) && !Files.isDirectory(root)) {
      throw new InvalidSpillOptionsException("spill directory " + root + " is not a directory");
    }
    try {
      Files.createDirectories(root);
    } catch (IOException failure) {
      throw new InvalidSpillOptionsException(
          "spill directory " + root + " cannot be created: " + failure, failure);
    }
    if (!Files.isWritable(root)) {
      throw new InvalidSpillOptionsException("spill directory " + root + " is not writable");
    }
    removeStale(root);
    Path owner =
        root.resolve(
            OWNER_PREFIX
                + ProcessHandle.current().pid()
                + "-"
                + HexFormat.of().toHexDigits(new SecureRandom().nextLong()));
    FileChannel channel = null;
    try {
      Files.createDirectory(owner);
      channel =
          FileChannel.open(
              owner.resolve(LOCK_FILE), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      FileLock lock = channel.lock();
      return new SpillManager(options, owner, channel, lock, Files.getFileStore(owner));
    } catch (IOException failure) {
      try {
        if (channel != null) {
          channel.close();
        }
        deleteTree(owner);
      } catch (IOException | RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw new InvalidSpillOptionsException(
          "spill directory " + root + " cannot be used: " + failure, failure);
    }
  }

  /** Whether spilling is on. */
  public boolean enabled() {
    return options.enabled();
  }

  /** The configured options. */
  public SpillOptions options() {
    return options;
  }

  /** This database's owner directory; {@code null} with spilling off. */
  public Path ownerDirectory() {
    return ownerDirectory;
  }

  /** The bytes of spill files that exist now. */
  public long usedBytes() {
    return usedBytes.get();
  }

  /** The most spill bytes that existed at once. */
  public long highWaterBytes() {
    return highWaterBytes.get();
  }

  /**
   * The spill directory of execution {@code executionId}, created on its first file.
   *
   * @throws IllegalStateException with spilling off or after close
   */
  public SpillDirectory openExecution(long executionId) {
    if (!enabled()) {
      throw new IllegalStateException("spilling is off");
    }
    if (closed) {
      throw new IllegalStateException("the spill manager is closed");
    }
    return new SpillDirectory(this, ownerDirectory.resolve("exec-" + executionId));
  }

  @Override
  public void reserve(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative spill reservation: " + bytes);
    }
    long quota = options.quotaBytes();
    while (true) {
      long used = usedBytes.get();
      long next = used + bytes;
      if (quota > 0 && next > quota) {
        throw new SpillException(
            "spill quota exceeded: "
                + used
                + " bytes spilled + "
                + bytes
                + " requested exceeds the quota of "
                + quota
                + " bytes");
      }
      if (usedBytes.compareAndSet(used, next)) {
        highWaterBytes.accumulateAndGet(next, Math::max);
        break;
      }
    }
    long usable;
    try {
      usable = store.getUsableSpace();
    } catch (IOException failure) {
      usedBytes.addAndGet(-bytes);
      throw new SpillException("cannot read the spill disk's free space: " + failure, failure);
    }
    if (usable < bytes) {
      usedBytes.addAndGet(-bytes);
      throw new SpillException(
          "spill disk full: "
              + usable
              + " usable bytes on "
              + store
              + " < "
              + bytes
              + " requested");
    }
  }

  @Override
  public void release(long bytes) {
    usedBytes.addAndGet(-bytes);
  }

  /** Removes the owner directory with everything left in it and releases the lock; idempotent. */
  @Override
  public void close() {
    if (closed || !enabled()) {
      closed = true;
      return;
    }
    closed = true;
    IOException failure = null;
    try {
      lock.release();
      lockChannel.close();
    } catch (IOException e) {
      failure = e;
    }
    try {
      deleteTree(ownerDirectory);
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      } else {
        failure.addSuppressed(e);
      }
    }
    if (failure != null) {
      throw new SpillException(
          "cannot remove spill directory " + ownerDirectory + ": " + failure, failure);
    }
  }

  /** Removes every owner directory under {@code root} whose lock no live database holds. */
  private static void removeStale(Path root) {
    try (DirectoryStream<Path> owners = Files.newDirectoryStream(root, OWNER_PREFIX + "*")) {
      for (Path owner : owners) {
        if (Files.isDirectory(owner)
            && !Files.isSymbolicLink(owner)
            && !ofThisProcess(owner)
            && !isLive(owner)) {
          deleteTree(owner);
        }
      }
    } catch (IOException failure) {
      throw new InvalidSpillOptionsException(
          "spill directory " + root + " cannot be cleaned: " + failure, failure);
    }
  }

  /** Whether {@code owner} was created by this process; see the class comment. */
  private static boolean ofThisProcess(Path owner) {
    String prefix = OWNER_PREFIX + ProcessHandle.current().pid() + "-";
    return owner.getFileName().toString().startsWith(prefix);
  }

  /** Whether a live database of another process holds {@code owner}'s lock. */
  private static boolean isLive(Path owner) throws IOException {
    Path lockFile = owner.resolve(LOCK_FILE);
    if (!Files.exists(lockFile)) {
      return false;
    }
    try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
      FileLock probe = channel.tryLock();
      if (probe == null) {
        return true;
      }
      probe.release();
      return false;
    } catch (OverlappingFileLockException heldHere) {
      return true;
    }
  }

  /** Deletes {@code directory} and everything in it, without following symbolic links. */
  static void deleteTree(Path directory) throws IOException {
    if (!Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
        for (Path entry : entries) {
          deleteTree(entry);
        }
      }
    }
    Files.deleteIfExists(directory);
  }
}
