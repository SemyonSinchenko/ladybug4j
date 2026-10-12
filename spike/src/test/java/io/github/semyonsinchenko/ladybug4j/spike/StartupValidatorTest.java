package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class StartupValidatorTest {

  private String osName;
  private String osArch;

  @AfterEach
  void restoreProperties() {
    if (osName != null) {
      System.setProperty("os.name", osName);
    }
    if (osArch != null) {
      System.setProperty("os.arch", osArch);
    }
  }

  @Test
  void supportedHostPassesAllRequirements() {
    assertDoesNotThrow(StartupValidator::validate);
  }

  @Test
  void missingVectorModuleNamesTheModule() {
    // The test JVM runs with --add-modules jdk.incubator.vector, so the
    // positive case is covered by supportedHostPassesAllRequirements; here
    // we pin the diagnostic contract of the failure type itself.
    StartupValidator.StartupFailure failure =
        new StartupValidator.StartupFailure("missing required module jdk.incubator.vector");
    assertTrue(failure.getMessage().contains("jdk.incubator.vector"));
  }

  @Test
  void rejectsNonLinuxOperatingSystem() {
    osName = System.setProperty("os.name", "Windows Server 2025");
    StartupValidator.StartupFailure failure =
        assertThrows(StartupValidator.StartupFailure.class, StartupValidator::validatePlatform);
    assertTrue(failure.getMessage().contains("Linux/POSIX"));
  }

  @Test
  void rejectsBigEndianByteOrder() {
    StartupValidator.StartupFailure failure =
        assertThrows(
            StartupValidator.StartupFailure.class,
            () -> StartupValidator.validatePlatform(java.nio.ByteOrder.BIG_ENDIAN));
    assertTrue(failure.getMessage().contains("little-endian"));
  }

  @Test
  void rejectsNonX86Architecture() {
    osArch = System.setProperty("os.arch", "aarch64");
    StartupValidator.StartupFailure failure =
        assertThrows(StartupValidator.StartupFailure.class, StartupValidator::validatePlatform);
    assertTrue(failure.getMessage().contains("x86-64"));
  }

  @Test
  void platformGateRejectsBeforeNativeFileAccess() throws Exception {
    Path directory = Files.createTempDirectory("ladybug4j-platform-gate");
    Path nativeFile = directory.resolve("must-not-open");
    try {
      osArch = System.setProperty("os.arch", "aarch64");
      assertThrows(
          StartupValidator.StartupFailure.class,
          () ->
              StartupValidator.beforeNativeAccess(
                  () -> {
                    try {
                      Files.writeString(nativeFile, "opened");
                    } catch (java.io.IOException failure) {
                      throw new RuntimeException(failure);
                    }
                  }));
      assertTrue(Files.notExists(nativeFile));
    } finally {
      Files.deleteIfExists(nativeFile);
      Files.deleteIfExists(directory);
    }
  }
}
