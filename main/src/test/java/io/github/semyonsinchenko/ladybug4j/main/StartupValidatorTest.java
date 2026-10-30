package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
  void everyPresentAndMissingOptionCombinationIsReportedInListOrder() {
    for (int mask = 0; mask < 8; mask++) {
      boolean vectorModule = (mask & 1) != 0;
      boolean nativeAccess = (mask & 2) != 0;
      boolean nioOpened = (mask & 4) != 0;
      List<String> expected = new ArrayList<>();
      if (!vectorModule) {
        expected.add("--add-modules=jdk.incubator.vector");
      }
      if (!nativeAccess) {
        expected.add("--enable-native-access=ALL-UNNAMED");
      }
      if (!nioOpened) {
        expected.add("--add-opens=java.base/java.nio=ALL-UNNAMED");
      }
      assertEquals(
          expected,
          StartupValidator.missingJvmOptions(vectorModule, nativeAccess, nioOpened),
          "mask " + mask);
      if (expected.isEmpty()) {
        assertDoesNotThrow(() -> StartupValidator.validateJvmOptions(true, true, true));
      } else {
        StartupValidator.StartupFailure failure =
            assertThrows(
                StartupValidator.StartupFailure.class,
                () -> StartupValidator.validateJvmOptions(vectorModule, nativeAccess, nioOpened));
        assertEquals(
            "missing required JVM options: "
                + String.join(", ", expected)
                + "; start the JVM with "
                + String.join(" ", expected),
            failure.getMessage(),
            "mask " + mask);
      }
    }
  }

  @Test
  void allMissingListsTheRequiredOptionsInOrder() {
    assertEquals(RequiredJvmOptions.all(), StartupValidator.missingJvmOptions(false, false, false));
  }

  @Test
  void theOptionsResourceTheLauncherAndTheValidatorAgree() throws Exception {
    List<String> listed = new ArrayList<>();
    try (var in =
        StartupValidatorTest.class
            .getClassLoader()
            .getResourceAsStream(RequiredJvmOptions.RESOURCE)) {
      for (String line :
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
        if (!line.isBlank()) {
          listed.add(line);
        }
      }
    }
    assertEquals(
        List.of(
            "--add-modules=jdk.incubator.vector",
            "--enable-native-access=ALL-UNNAMED",
            "--add-opens=java.base/java.nio=ALL-UNNAMED"),
        listed,
        "one command-line argument per line");
    assertEquals(listed, RequiredJvmOptions.all());
    assertEquals(listed, StartupValidator.missingJvmOptions(false, false, false));
    assertEquals(String.join("\n", listed) + "\n", Launcher.jvmOptions());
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
