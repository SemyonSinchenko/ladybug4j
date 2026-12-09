package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The spill files of one execution, in its own subdirectory of the database's owner directory. File
 * names are chosen by the engine: a caller's label, checked against a fixed pattern, and a sequence
 * number, so no file name comes from query text or user values and no path leaves the directory.
 *
 * <p>Lifetime: one per execution ({@code EXECUTION_GLOBAL}), created lazily on its first file;
 * {@link #close()} deletes every file it created, finished or not, returns their spill space, and
 * removes the subdirectory. It runs when the execution ends on every path, after its workers were
 * joined. Creating files is thread-safe.
 */
public final class SpillDirectory implements AutoCloseable {

  private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9_-]{1,64}");

  private final SpillManager manager;
  private final Path directory;
  private final AtomicLong sequence = new AtomicLong();
  private final List<SpillWriter> writers = new ArrayList<>();
  private boolean created;
  private boolean closed;

  SpillDirectory(SpillManager manager, Path directory) {
    this.manager = manager;
    this.directory = directory;
  }

  /** The execution's subdirectory; it exists once the first file was created. */
  public Path path() {
    return directory;
  }

  /**
   * Creates a new spill file labelled {@code label} and writes its schema message.
   *
   * @throws SpillException if {@code label} is not 1 to 64 letters, digits, {@code _} or {@code -}
   *     (nothing is created then), if the file cannot be created, or if the space is exhausted
   */
  public SpillWriter newFile(String label, SpillSchema schema, MemoryMetrics metrics) {
    return newArrowFile(label, schema.arrow(), metrics);
  }

  /**
   * Creates a new spill file labelled {@code label} with an Arrow schema; see {@link
   * #newFile(String, SpillSchema, MemoryMetrics)}.
   */
  SpillWriter newArrowFile(String label, Schema schema, MemoryMetrics metrics) {
    if (label == null || !LABEL.matcher(label).matches()) {
      throw new SpillException("invalid spill file label: " + label);
    }
    Path path = directory.resolve(label + "-" + sequence.incrementAndGet() + ".arrows");
    if (!path.normalize().getParent().equals(directory.normalize())) {
      throw new SpillException("spill path escapes its directory: " + path);
    }
    synchronized (this) {
      if (closed) {
        throw new IllegalStateException("the spill directory of " + directory + " is closed");
      }
      if (!created) {
        try {
          Files.createDirectories(directory);
        } catch (IOException failure) {
          throw new SpillException(
              "cannot create spill directory " + directory + ": " + failure, failure);
        }
        created = true;
      }
    }
    SpillWriter writer = SpillWriter.create(path, schema, manager, metrics);
    synchronized (this) {
      if (closed) {
        writer.close();
        throw new IllegalStateException("the spill directory of " + directory + " is closed");
      }
      writers.add(writer);
    }
    return writer;
  }

  /**
   * Deletes every file this directory created and the directory itself; idempotent. The space of
   * every file returns to the spill space even when the file system refuses a deletion.
   *
   * @throws SpillException if a file or the directory cannot be deleted
   */
  @Override
  public void close() {
    List<SpillWriter> toDelete;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      toDelete = List.copyOf(writers);
      writers.clear();
    }
    RuntimeException failure = null;
    for (SpillWriter writer : toDelete) {
      try {
        writer.discard();
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    try {
      SpillManager.deleteTree(directory);
    } catch (IOException e) {
      SpillException deletion =
          new SpillException("cannot remove spill directory " + directory + ": " + e, e);
      if (failure == null) {
        failure = deletion;
      } else {
        failure.addSuppressed(deletion);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }
}
