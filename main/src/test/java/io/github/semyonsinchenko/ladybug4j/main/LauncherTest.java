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
  void walInspectSubcommandRendersTheWalReport(@org.junit.jupiter.api.io.TempDir Path tempDir)
      throws Exception {
    Path wal = tempDir.resolve("routing.wal");
    byte[] databaseId = new byte[16];
    for (int i = 0; i < 16; i++) {
      databaseId[i] =
          (byte)
              Integer.parseInt("010a4c5d3694c68dab44184eef1b79ce".substring(2 * i, 2 * i + 2), 16);
    }
    // Header + one BEGIN record frame, checksums enabled.
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(databaseId);
    out.write(1);
    out.writeBytes(longBytes(WalRoutingSupport.checksum(out.toByteArray())));
    byte[] begin = new byte[] {1, 0, 0, 0, 0, 0, 0, 0, 1};
    out.writeBytes(begin);
    out.writeBytes(longBytes(WalRoutingSupport.checksum(begin)));
    byte[] commit = new byte[] {1, 0, 0, 0, 0, 0, 0, 0, 2};
    out.writeBytes(commit);
    out.writeBytes(longBytes(WalRoutingSupport.checksum(commit)));
    java.nio.file.Files.write(wal, out.toByteArray());
    String output = run("wal", "inspect", wal.toString(), "--json");
    assertTrue(output.contains("\"compatibilityLevel\": \"W0\""), output);
    assertTrue(output.contains("\"suffix\": \"CLEAN\""), output);
  }

  private static byte[] longBytes(long value) {
    byte[] raw = new byte[8];
    for (int i = 0; i < 8; i++) {
      raw[i] = (byte) (value >>> (8 * i));
    }
    return raw;
  }

  @Test
  void inspectSubcommandRendersTheFormatReport(@org.junit.jupiter.api.io.TempDir Path tempDir)
      throws Exception {
    Path fixture =
        java.nio.file.Paths.get("..", "fixtures", "native-v49", "databases", "fixture-db")
            .toAbsolutePath()
            .normalize();
    Path copy = tempDir.resolve("fixture-db");
    java.nio.file.Files.copy(fixture, copy);
    String output = run("inspect", copy.toString(), "--json");
    assertTrue(output.contains("\"compatibilityLevel\": \"F0\""), output);
    assertTrue(output.contains("\"databaseId\": \"9161d910-b29b-4756-9ef9-51a03e15939f\""));
  }
}
