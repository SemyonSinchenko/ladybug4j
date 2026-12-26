package io.github.semyonsinchenko.ladybug4j.common.support;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.nio.ByteOrder;

/**
 * The single platform gate for native-file access: little-endian x86-64 Linux/POSIX. Every stage
 * that opens a native database, WAL, or shadow artifact calls {@link #requireSupported()} before
 * the first file access; no stage re-derives the checks. It also records whether the optional
 * Vector API and JFR modules are present.
 */
public final class PlatformSupport {

  /**
   * Whether the {@code jdk.incubator.vector} module is in the boot layer. Without it every Vector
   * API flavor stays off and the scalar loops, which are complete, run instead. A caller tests this
   * before it touches a class that imports {@code jdk.incubator.vector}, so such a class is never
   * loaded without the module.
   */
  public static final boolean VECTOR_API =
      ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent();

  /**
   * Whether the {@code jdk.jfr} module is in the boot layer. Without it no JFR event is created or
   * committed: every emission site tests this before it touches an event class, so an event class,
   * whose superclass lives in {@code jdk.jfr}, is never loaded without the module.
   */
  public static final boolean JFR = ModuleLayer.boot().findModule("jdk.jfr").isPresent();

  private PlatformSupport() {}

  /** Fails with {@link UnsupportedPlatformException} unless the host is a supported platform. */
  public static void requireSupported() {
    requireSupported(ByteOrder.nativeOrder());
  }

  /** Overload for callers that already hold the effective byte order. */
  public static void requireSupported(ByteOrder byteOrder) {
    String os = System.getProperty("os.name", "");
    if (!os.toLowerCase().contains(NativeFormat.OPERATING_SYSTEM.toLowerCase())) {
      throw new UnsupportedPlatformException(
          "unsupported operating system '" + os + "'; this build supports Linux/POSIX only");
    }
    String arch = System.getProperty("os.arch", "");
    // "amd64" is the JVM's os.arch spelling of x86-64.
    if (!arch.equals("amd64") && !arch.equals(NativeFormat.ARCHITECTURE)) {
      throw new UnsupportedPlatformException(
          "unsupported architecture '" + arch + "'; this build supports x86-64 only");
    }
    if (byteOrder != NativeLayouts.ORDER) {
      throw new UnsupportedPlatformException(
          "unsupported byte order " + byteOrder + "; this build supports little-endian only");
    }
  }
}
