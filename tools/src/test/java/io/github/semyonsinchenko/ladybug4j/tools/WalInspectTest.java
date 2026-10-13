package io.github.semyonsinchenko.ladybug4j.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** CLI behavior of {@code wal inspect}: usage errors, exit codes, and stable output. */
class WalInspectTest {

  @TempDir Path tempDir;

  /** Writes the smallest valid checksum-enabled WAL: header + BEGIN + COMMIT. */
  private Path writeValidWal(String name) throws Exception {
    byte[] databaseId = new byte[16];
    for (int i = 0; i < 16; i++) {
      databaseId[i] =
          (byte)
              Integer.parseInt("010a4c5d3694c68dab44184eef1b79ce".substring(2 * i, 2 * i + 2), 16);
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(databaseId);
    out.write(1);
    out.writeBytes(longBytes(WalTestSupport.checksum(out.toByteArray())));
    appendFrame(out, 1);
    appendFrame(out, 2);
    Path file = tempDir.resolve(name);
    Files.write(file, out.toByteArray());
    return file;
  }

  private static void appendFrame(ByteArrayOutputStream out, int typeCode) {
    byte[] covered = new byte[9];
    covered[0] = 1;
    covered[8] = (byte) typeCode;
    out.writeBytes(covered);
    out.writeBytes(longBytes(WalTestSupport.checksum(covered)));
  }

  private static byte[] longBytes(long value) {
    byte[] raw = new byte[8];
    for (int i = 0; i < 8; i++) {
      raw[i] = (byte) (value >>> (8 * i));
    }
    return raw;
  }

  private record Run(int exit, String out, String err) {}

  private Run run(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int exit =
        WalInspect.run(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void usageErrorsExit2WithStableDocuments() throws Exception {
    assertEquals(2, run().exit());
    assertEquals(2, run("--json").exit());
    assertEquals(2, run("--bogus", "x.wal").exit());
    assertEquals(2, run("a.wal", "b.wal").exit());
    Run usage = run();
    assertTrue(usage.err().contains("wal inspect <wal-artifact> [--json]"));
  }

  @Test
  void aValidWalExits0WithHumanAndJsonOutput() throws Exception {
    Path wal = writeValidWal("valid.wal");
    Run human = run(wal.toString());
    assertEquals(0, human.exit());
    assertTrue(human.out().contains("compatibility:      W0"));
    assertTrue(human.out().contains("checksums:          enabled"));
    assertTrue(human.out().contains("tail:               CLEAN"));
    assertTrue(human.out().contains("unsupported; W0 inspection does not replay"));

    Run json = run(wal.toString(), "--json");
    assertEquals(0, json.exit());
    assertTrue(json.out().startsWith("{"));
    assertTrue(json.out().contains("\"compatibilityLevel\": \"W0\""));
    assertTrue(json.out().contains("\"suffix\": \"CLEAN\""));
    assertTrue(json.out().contains("\"lastCommitEndOffset\": " + Files.size(wal)));
    assertTrue(json.out().contains("\"records\": ["));

    // Byte-identical repeated inspection.
    Run again = run(wal.toString(), "--json");
    assertEquals(json.out(), again.out());
  }

  @Test
  void aCorruptWalStillProducesADeterministicReport() throws Exception {
    Path wal = writeValidWal("corrupt.wal");
    byte[] bytes = Files.readAllBytes(wal);
    bytes[35] ^= 0x01; // first frame's stored checksum byte
    Files.write(wal, bytes);
    Run json = run(wal.toString(), "--json");
    assertEquals(0, json.exit());
    assertTrue(json.out().contains("\"suffix\": \"CORRUPT\""));
    assertTrue(json.out().contains("CHECKSUM_MISMATCH"));
    assertTrue(json.out().contains("\"firstAffectedOffset\": 25"));
  }

  @Test
  void aMissingFileExits1WithTheInvalidFormatDocument() {
    Run missing = run(tempDir.resolve("nope.wal").toString(), "--json");
    assertEquals(1, missing.exit());
    assertTrue(missing.err().contains("\"invalid-format\""));
  }
}
