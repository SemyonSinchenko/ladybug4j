package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedPlatformException;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Fails startup with a named-requirement diagnostic when a required JVM option or platform
 * requirement is absent. Runs before any query processing.
 *
 * <p>The platform checks here are also the first half of the native-file gate: later stages must
 * call {@link #validatePlatform()} (or reuse this validator) before opening any native database,
 * WAL, or shadow artifact.
 */
public final class StartupValidator {

  private StartupValidator() {}

  /** Validates every mandatory module, JVM option, and platform requirement. */
  public static void validate() {
    validateJavaVersion();
    validateJvmOptions();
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

  /**
   * Fails when any {@link LaunchJvmOptions#required() required JVM option} is absent, naming every
   * missing option in list order in one diagnostic. The vector module is not required. Native
   * access is probed on the modules that call restricted methods ({@code common} and {@code
   * storage}); on the class path both are the unnamed module, and on the module path the diagnostic
   * names the module-path form of the option.
   */
  public static void validateJvmOptions() {
    validateJvmOptions(
        PlatformSupport.class.getModule().isNativeAccessEnabled()
            && PageFile.class.getModule().isNativeAccessEnabled(),
        StartupValidator.class.getModule().isNamed());
  }

  /** Decision half of {@link #validateJvmOptions()} on the class path, taking the probed facts. */
  static void validateJvmOptions(boolean nativeAccess) {
    validateJvmOptions(nativeAccess, false);
  }

  /** Decision half of {@link #validateJvmOptions()}, taking the probed facts. */
  static void validateJvmOptions(boolean nativeAccess, boolean modulePath) {
    List<String> missing = missingJvmOptions(nativeAccess);
    if (modulePath) {
      missing.replaceAll(LaunchJvmOptions::modulePathForm);
    }
    if (!missing.isEmpty()) {
      throw new StartupFailure(
          "missing required JVM options: "
              + String.join(", ", missing)
              + "; start the JVM with "
              + String.join(" ", missing));
    }
  }

  /** Missing options in {@link LaunchJvmOptions#required()} order. */
  static List<String> missingJvmOptions(boolean nativeAccess) {
    List<String> missing = new ArrayList<>();
    if (!nativeAccess) {
      missing.add(LaunchJvmOptions.NATIVE_ACCESS);
    }
    return missing;
  }

  /**
   * Validates the supported platform (little-endian x86-64 Linux/POSIX). Reads the standard system
   * properties at call time so tests can exercise each rejection branch.
   */
  public static void validatePlatform() {
    validatePlatform(ByteOrder.nativeOrder());
  }

  /**
   * Runs a native-file access only after platform validation succeeds. Storage stages call the
   * shared {@link PlatformSupport} gate directly; this boundary wraps it for main-layer entry
   * points.
   */
  public static void beforeNativeAccess(Runnable nativeAccess) {
    validatePlatform();
    nativeAccess.run();
  }

  /** Overload for tests: validates the platform against an explicit byte order. */
  public static void validatePlatform(ByteOrder byteOrder) {
    try {
      PlatformSupport.requireSupported(byteOrder);
    } catch (UnsupportedPlatformException failure) {
      throw new StartupFailure(failure.getMessage());
    }
  }

  /** Deterministic startup failure naming the missing requirement. */
  public static final class StartupFailure extends RuntimeException {
    public StartupFailure(String message) {
      super(message);
    }
  }
}
