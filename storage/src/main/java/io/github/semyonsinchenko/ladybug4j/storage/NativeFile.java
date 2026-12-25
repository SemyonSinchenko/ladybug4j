package io.github.semyonsinchenko.ladybug4j.storage;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * The local {@link ByteSource}: one read-only POSIX file descriptor read with positional {@code
 * pread}, as native {@code LocalFileInfo} does. Unlike a {@code FileChannel}, a thread interrupt
 * never closes the descriptor and the read path never reads or clears the interrupt status, so a
 * database's shared handle survives interrupts of any thread that reads through it.
 *
 * <p>Ownership: the owner opens the descriptor once and closes it once. Reads take no lock; the
 * owner guarantees that no read overlaps or follows {@link #close()}, as {@link PageFile} does with
 * its lease accounting.
 */
public final class NativeFile implements ByteSource {

  // Linux x86-64 values; PlatformSupport rejects every other platform before a descriptor opens.
  private static final int O_RDONLY = 0;
  private static final int O_CLOEXEC = 0x80000;
  private static final int SEEK_END = 2;
  private static final int EINTR = 4;
  private static final int ENOENT = 2;

  /** A bounded retry count for {@code EINTR}; a signal storm fails the read instead of spinning. */
  private static final int MAX_EINTR_RETRIES = 16;

  private final int fd;
  private final long sizeBytes;
  // The struct flock of the record-lock calls, allocated once: a fresh arena per call put a new
  // memory session kind into the steady state of the query thread, and its memory accesses then
  // deoptimized (measured 8x on one-CPU LDBC queries). Callers serialize the calls.
  private final MemorySegment flock = Arena.ofAuto().allocate(FLOCK_BYTES, 8);
  private boolean closed;

  private NativeFile(int fd, long sizeBytes) {
    this.fd = fd;
    this.sizeBytes = sizeBytes;
  }

  /**
   * Opens {@code path} with {@code O_RDONLY | O_CLOEXEC} and reads its size once.
   *
   * @throws NoSuchFileException when the file does not exist
   * @throws IOException for every other {@code open} or {@code lseek} failure, naming the errno
   * @throws FormatException when the JVM does not grant this module native access
   */
  public static NativeFile open(Path path) throws IOException {
    PlatformSupport.requireSupported();
    requireNativeAccess(NativeFile.class.getModule().isNativeAccessEnabled());
    MemorySegment state = Libc.callState();
    int fd;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment cPath = arena.allocateFrom(path.toString());
      try {
        fd = (int) Libc.OPEN.invokeExact(state, cPath, O_RDONLY | O_CLOEXEC, 0);
      } catch (Throwable t) {
        throw linkageFailure("open", t);
      }
    }
    if (fd < 0) {
      int errno = Libc.errno(state);
      if (errno == ENOENT) {
        throw new NoSuchFileException(path.toString());
      }
      throw new IOException("open failed with errno " + errno);
    }
    long size;
    try {
      size = (long) Libc.LSEEK.invokeExact(state, fd, 0L, SEEK_END);
    } catch (Throwable t) {
      closeDescriptor(fd);
      throw linkageFailure("lseek", t);
    }
    if (size < 0) {
      int errno = Libc.errno(state);
      closeDescriptor(fd);
      throw new IOException("lseek failed with errno " + errno);
    }
    return new NativeFile(fd, size);
  }

  /**
   * Fails with a clear diagnostic when native access is not enabled, instead of a restricted-method
   * warning now and a linkage error in a later JDK.
   */
  static void requireNativeAccess(boolean enabled) {
    if (!enabled) {
      throw new FormatException(
          "native file access is disabled at database open: run the JVM with"
              + " --enable-native-access=ALL-UNNAMED");
    }
  }

  // Linux x86-64 struct flock: short l_type, short l_whence, then off_t l_start and l_len at 8 and
  // 16, pid_t l_pid at 24; 32 bytes.
  private static final int F_SETLK = 6;
  private static final short F_RDLCK = 0;
  private static final short F_UNLCK = 2;
  private static final long FLOCK_BYTES = 32;

  /**
   * Tries to take a shared whole-file POSIX record lock ({@code F_RDLCK}) on this descriptor
   * without waiting, as native {@code LocalFileSystem::openFile} takes its locks with {@code
   * F_SETLK}. Returns whether the lock is held; {@code false} when another process holds a
   * conflicting lock, such as a native writer's exclusive lock, or the filesystem has no record
   * locks. The lock belongs to the process and is released by {@link #unlock()} or by closing any
   * descriptor of the file.
   *
   * @throws IOException when the handle is closed
   */
  @Override
  public boolean tryLockShared() throws IOException {
    return setLock(F_RDLCK);
  }

  /**
   * Releases this process's record lock on the file; a no-op when none is held.
   *
   * @throws IOException when the handle is closed or {@code fcntl} fails
   */
  @Override
  public void unlock() throws IOException {
    if (!setLock(F_UNLCK)) {
      throw new IOException("fcntl F_UNLCK failed with errno " + Libc.errno(Libc.callState()));
    }
  }

  private boolean setLock(short type) throws IOException {
    if (closed) {
      throw new IOException("native file is closed");
    }
    MemorySegment state = Libc.callState();
    // l_whence SEEK_SET, l_start 0 and l_len 0 (to end of file) stay zero; only l_type changes.
    flock.set(java.lang.foreign.ValueLayout.JAVA_SHORT, 0, type);
    int rc;
    try {
      rc = (int) Libc.FCNTL.invokeExact(state, fd, F_SETLK, flock);
    } catch (Throwable t) {
      throw linkageFailure("fcntl", t);
    }
    return rc == 0;
  }

  /** The file size read at open; positional reads do not depend on the file offset. */
  @Override
  public long sizeBytes() {
    return sizeBytes;
  }

  /**
   * Reads up to {@code dest.remaining()} bytes at {@code fileOffset} into a direct buffer, such as
   * a reused staging page over governed native memory, looping until the buffer is full or the file
   * ends. The buffer's position and limit are not changed.
   *
   * @return the number of bytes read; less than requested only at end of file
   * @throws IOException when {@code pread} fails or the handle is closed
   */
  @Override
  public long read(ByteBuffer dest, long fileOffset) throws IOException {
    if (!dest.isDirect()) {
      throw new IllegalArgumentException("native reads need a direct buffer");
    }
    return read(Libc.PREAD, MemorySegment.ofBuffer(dest), fileOffset);
  }

  /**
   * Reads up to {@code length} bytes at {@code fileOffset} into {@code dest} at {@code destOffset}
   * through a critical downcall, which alone may pass heap memory to native code. Same contract as
   * {@link #read(ByteBuffer, long)}.
   */
  @Override
  public long read(byte[] dest, int destOffset, int length, long fileOffset) throws IOException {
    return read(
        Libc.PREAD_CRITICAL, MemorySegment.ofArray(dest).asSlice(destOffset, length), fileOffset);
  }

  private long read(MethodHandle pread, MemorySegment dest, long fileOffset) throws IOException {
    if (closed) {
      throw new IOException("native file is closed");
    }
    if (fileOffset < 0) {
      throw new IOException("negative file offset " + fileOffset);
    }
    MemorySegment state = Libc.callState();
    long length = dest.byteSize();
    long total = 0;
    int interruptedCalls = 0;
    while (total < length) {
      MemorySegment target = total == 0 ? dest : dest.asSlice(total);
      long read;
      try {
        read = (long) pread.invokeExact(state, fd, target, length - total, fileOffset + total);
      } catch (Throwable t) {
        throw linkageFailure("pread", t);
      }
      if (read == 0) {
        break;
      }
      if (read < 0) {
        int errno = Libc.errno(state);
        if (errno == EINTR && interruptedCalls < MAX_EINTR_RETRIES) {
          interruptedCalls++;
          continue;
        }
        throw new IOException(
            "pread failed with errno " + errno + " at file offset " + (fileOffset + total));
      }
      total += read;
    }
    return total;
  }

  /** Idempotently closes the descriptor. */
  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    int errno = closeDescriptor(fd);
    if (errno != 0) {
      throw new IOException("close failed with errno " + errno);
    }
  }

  /** Closes {@code fd} exactly once; returns the errno on failure and 0 on success. */
  private static int closeDescriptor(int fd) {
    MemorySegment state = Libc.callState();
    int result;
    try {
      result = (int) Libc.CLOSE.invokeExact(state, fd);
    } catch (Throwable t) {
      throw linkageFailure("close", t);
    }
    // POSIX leaves the descriptor state unspecified after EINTR from close; Linux has released it,
    // so a retry could close a descriptor another thread just opened.
    return result < 0 ? Libc.errno(state) : 0;
  }

  private static IllegalStateException linkageFailure(String function, Throwable t) {
    if (t instanceof RuntimeException runtime) {
      throw runtime;
    }
    if (t instanceof Error error) {
      throw error;
    }
    return new IllegalStateException("native " + function + " downcall failed", t);
  }

  /**
   * The libc downcalls, initialized only after the native-access check so a JVM without the
   * permission fails with a diagnostic instead of linking.
   */
  private static final class Libc {

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LOOKUP = LINKER.defaultLookup();
    private static final StructLayout CALL_STATE = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO =
        CALL_STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
    private static final Linker.Option CAPTURE_ERRNO = Linker.Option.captureCallState("errno");

    // open is variadic: the mode is passed as its first variadic argument.
    static final MethodHandle OPEN =
        downcall(
            "open",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
            Linker.Option.firstVariadicArg(2));
    static final MethodHandle LSEEK =
        downcall("lseek", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_INT));
    static final MethodHandle CLOSE = downcall("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
    // fcntl is variadic: the struct flock pointer is its first variadic argument.
    static final MethodHandle FCNTL =
        downcall(
            "fcntl",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS),
            Linker.Option.firstVariadicArg(2));
    private static final FunctionDescriptor PREAD_DESCRIPTOR =
        FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG);
    static final MethodHandle PREAD = downcall("pread", PREAD_DESCRIPTOR);
    static final MethodHandle PREAD_CRITICAL =
        downcall("pread", PREAD_DESCRIPTOR, Linker.Option.critical(true));

    /**
     * One errno slot per thread, reused for every call; it is read only by the thread that made the
     * call, right after it returns.
     */
    private static final ThreadLocal<MemorySegment> STATE =
        ThreadLocal.withInitial(() -> Arena.ofAuto().allocate(CALL_STATE));

    private Libc() {}

    static MemorySegment callState() {
      return STATE.get();
    }

    static int errno(MemorySegment state) {
      return (int) ERRNO.get(state, 0L);
    }

    private static MethodHandle downcall(
        String name, FunctionDescriptor descriptor, Linker.Option... options) {
      MemorySegment symbol =
          LOOKUP
              .find(name)
              .orElseThrow(() -> new IllegalStateException("libc symbol " + name + " not found"));
      Linker.Option[] all = new Linker.Option[options.length + 1];
      System.arraycopy(options, 0, all, 0, options.length);
      all[options.length] = CAPTURE_ERRNO;
      return LINKER.downcallHandle(symbol, descriptor, all);
    }
  }
}
