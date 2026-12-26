package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.StartupValidator.StartupFailure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
  void missingNativeAccessIsReported() {
    assertEquals(List.of(), StartupValidator.missingJvmOptions(true));
    assertDoesNotThrow(() -> StartupValidator.validateJvmOptions(true));
    StartupValidator.StartupFailure failure =
        assertThrows(
            StartupValidator.StartupFailure.class,
            () -> StartupValidator.validateJvmOptions(false));
    assertEquals(
        "missing required JVM options: --enable-native-access=ALL-UNNAMED; start the JVM with"
            + " --enable-native-access=ALL-UNNAMED",
        failure.getMessage());
    assertEquals(LaunchJvmOptions.required(), StartupValidator.missingJvmOptions(false));
  }

  @Test
  void theOptionsResourceTheLauncherAndTheValidatorAgree() throws Exception {
    List<String> listed = new ArrayList<>();
    try (var in =
        StartupValidatorTest.class
            .getClassLoader()
            .getResourceAsStream(LaunchJvmOptions.RESOURCE)) {
      for (String line :
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
        if (!line.isBlank()) {
          listed.add(line);
        }
      }
    }
    assertEquals(
        List.of("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED"),
        listed,
        "one command-line argument per line");
    assertEquals(listed, LaunchJvmOptions.all());
    assertEquals(listed.subList(1, 2), StartupValidator.missingJvmOptions(false));
    assertEquals(String.join("\n", listed) + "\n", Launcher.jvmOptions());
  }

  @Test
  void onTheModulePathTheDiagnosticNamesTheModules() {
    StartupFailure failure =
        assertThrows(StartupFailure.class, () -> StartupValidator.validateJvmOptions(false, true));
    assertEquals(
        "missing required JVM options:"
            + " --enable-native-access=io.github.semyonsinchenko.ladybug4j.common,"
            + "io.github.semyonsinchenko.ladybug4j.storage; start the JVM with"
            + " --enable-native-access=io.github.semyonsinchenko.ladybug4j.common,"
            + "io.github.semyonsinchenko.ladybug4j.storage",
        failure.getMessage());
  }

  @Test
  void testJvmCarriesEveryRequiredOption() {
    assertDoesNotThrow(() -> StartupValidator.validateJvmOptions());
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
