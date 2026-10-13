package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class LauncherTest {

  private static String run(String... args) {
    PrintStream originalOut = System.out;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      Launcher.main(args);
    } finally {
      System.setOut(originalOut);
    }
    return captured.toString(StandardCharsets.UTF_8);
  }

  @Test
  void defaultOutputCarriesVersionAndSupportMatrix() {
    String output = run();
    assertTrue(output.startsWith("ladybug4j 0.1.0"));
    assertTrue(output.contains("\"generator\": \"ladybug4j support registry\""));
    assertTrue(output.contains("LBJ-main-launcher"));
  }

  @Test
  void versionFlagCarriesVersionAndSupportMatrix() {
    String output = run("--version");
    assertTrue(output.startsWith("ladybug4j 0.1.0"));
    assertTrue(output.contains("LBJ-common-internal-id"));
  }

  @Test
  void supportMatrixFlagCarriesOnlyTheMatrix() {
    String output = run("--support-matrix");
    assertTrue(output.startsWith("{"));
    assertTrue(output.contains("LBJ-main-launcher"));
  }

  @Test
  void inspectSubcommandRendersTheFormatReport(@org.junit.jupiter.api.io.TempDir Path tempDir)
      throws Exception {
    Path fixture =
        java.nio.file.Paths.get("..", "fixtures", "native-v47", "databases", "fixture-db")
            .toAbsolutePath()
            .normalize();
    Path copy = tempDir.resolve("fixture-db");
    java.nio.file.Files.copy(fixture, copy);
    String output = run("inspect", copy.toString(), "--json");
    assertTrue(output.contains("\"compatibilityLevel\": \"F0\""), output);
    assertTrue(output.contains("\"databaseId\": \"4e791bef-4e18-44ab-8dc6-94365d4c0a01\""));
  }
}
