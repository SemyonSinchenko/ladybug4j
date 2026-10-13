package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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
}
