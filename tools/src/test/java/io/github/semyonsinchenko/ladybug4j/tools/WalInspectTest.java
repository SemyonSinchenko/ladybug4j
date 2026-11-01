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

  private static final int BEGIN_TRANSACTION = 1;
  private static final int COMMIT = 2;
  private static final int CHECKPOINT = 254;

  /** Writes the smallest valid checksum-enabled WAL: header + BEGIN + COMMIT. */
  private Path writeValidWal(String name) throws Exception {
    ByteArrayOutputStream out = header();
    appendFrame(out, BEGIN_TRANSACTION, new byte[0]);
    appendFrame(out, COMMIT, new byte[0]);
    Path file = tempDir.resolve(name);
    Files.write(file, out.toByteArray());
    return file;
  }

  private static ByteArrayOutputStream header() {
    // The database ID of the regenerated native-v49 WAL fixtures.
    String id = "9f93153ea051f99e56479bb210d96111";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < 16; i++) {
      out.write(Integer.parseInt(id.substring(2 * i, 2 * i + 2), 16));
    }
    out.write(1);
    out.writeBytes(longBytes(WalTestSupport.checksum(out.toByteArray())));
    return out;
  }

  /** One v0.22.1 frame: length, type byte, fields, the main catalog's empty trailer, checksum. */
  private static void appendFrame(ByteArrayOutputStream out, int typeCode, byte[] fields) {
    int payloadLength = 1 + fields.length + 8;
    byte[] covered = new byte[8 + payloadLength];
    covered[0] = (byte) payloadLength;
    covered[8] = (byte) typeCode;
    System.arraycopy(fields, 0, covered, 9, fields.length);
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
  void midFileCheckpointMarkersAreListedInBothRenderings() throws Exception {
    ByteArrayOutputStream out = header();
    appendFrame(out, BEGIN_TRANSACTION, new byte[0]);
    appendFrame(out, COMMIT, new byte[0]);
    int checkpointOffset = out.size();
    appendFrame(out, CHECKPOINT, longBytes(2));
    appendFrame(out, BEGIN_TRANSACTION, new byte[0]);
    appendFrame(out, COMMIT, new byte[0]);
    Path wal = tempDir.resolve("pinned.wal");
    Files.write(wal, out.toByteArray());

    Run human = run(wal.toString());
    assertEquals(0, human.exit());
    assertTrue(
        human.out().contains("checkpoint:         MID_FILE at offset " + checkpointOffset),
        human.out());
    assertTrue(human.out().contains("replay boundary:    " + Files.size(wal)), human.out());
    assertTrue(human.out().contains("CHECKPOINT_RECORD[254] DECODED bundle version 2"));

    Run json = run(wal.toString(), "--json");
    assertEquals(0, json.exit());
    assertTrue(json.out().contains("\"checkpoint\": \"MID_FILE\""), json.out());
    assertTrue(json.out().contains("\"checkpointOffsets\": [" + checkpointOffset + "]"));
    assertTrue(json.out().contains("\"lastCheckpointEndOffset\": " + (checkpointOffset + 33)));
    assertTrue(json.out().contains("\"bundleFormatVersion\": 2"));
    assertTrue(json.out().contains("\"ownerCatalogName\": \"\""));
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
