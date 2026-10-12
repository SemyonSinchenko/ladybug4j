package io.github.semyonsinchenko.ladybug4j.spike;

import java.nio.ByteOrder;

/**
 * Fails startup with a named-requirement diagnostic when a mandatory module or platform requirement
 * is absent. Runs before any query processing.
 *
 * <p>The platform checks here are also the first half of the native-file gate: later stages must
 * call {@link #validatePlatform()} (or reuse this validator) before opening any native database,
 * WAL, or shadow artifact.
 */
public final class StartupValidator {

  private StartupValidator() {}

  /** Validates every mandatory module and platform requirement. */
  public static void validate() {
    validateJavaVersion();
    validateVectorModule();
    validatePlatform();
  }

  /** Fails when production is not running on the pinned JDK feature release. */
  public static void validateJavaVersion() {
    int feature = Runtime.version().feature();
    if (feature != 25) {
      throw new StartupFailure(
          "unsupported Java feature version " + feature + "; this build requires JDK 25");
    }
  }

  /** Fails when the incubator vector module is not resolved in the boot layer. */
  public static void validateVectorModule() {
    if (ModuleLayer.boot().findModule("jdk.incubator.vector").isEmpty()) {
      throw new StartupFailure(
          "missing required module jdk.incubator.vector; "
              + "start the JVM with --add-modules jdk.incubator.vector");
    }
  }

  /**
   * Validates the supported platform (little-endian x86-64 Linux/POSIX). Reads the standard system
   * properties at call time so tests can exercise each rejection branch.
   */
  public static void validatePlatform() {
    validatePlatform(ByteOrder.nativeOrder());
  }

  /**
   * Runs a native-file access only after platform validation succeeds. Later storage stages use
   * this boundary rather than open paths directly.
   */
  public static void beforeNativeAccess(Runnable nativeAccess) {
    validatePlatform();
    nativeAccess.run();
  }

  /** Overload for tests: validates the platform against an explicit byte order. */
  public static void validatePlatform(ByteOrder byteOrder) {
    String os = System.getProperty("os.name", "");
    if (!os.toLowerCase().contains("linux")) {
      throw new StartupFailure(
          "unsupported operating system '" + os + "'; this build supports Linux/POSIX only");
    }
    String arch = System.getProperty("os.arch", "");
    if (!arch.equals("amd64") && !arch.equals("x86_64")) {
      throw new StartupFailure(
          "unsupported architecture '" + arch + "'; this build supports x86-64 only");
    }
    if (byteOrder != ByteOrder.LITTLE_ENDIAN) {
      throw new StartupFailure(
          "unsupported byte order " + byteOrder + "; this build supports little-endian only");
    }
  }

  /** Deterministic startup failure naming the missing requirement. */
  public static final class StartupFailure extends RuntimeException {
    public StartupFailure(String message) {
      super(message);
    }
  }
}
