package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A short seeded, timeout-bounded corruption sweep over the oracle database fixture: every
 * generated malformed input either inspects cleanly or fails through the stable format diagnostic.
 * No other exception type, leak, or hang is acceptable.
 */
class FormatCorruptionFuzzTest {

  private static final long SEED = 0x10AD47F0DEL;
  private static final int ITERATIONS = 3000;

  @Test
  @Timeout(120)
  void seededCorruptionsAlwaysFailThroughTheStableDiagnostic(@TempDir Path tempDir)
      throws Exception {
    byte[] database = Fixtures.bytes("databases/fixture-db");
    Random random = new Random(SEED);
    int successes = 0;
    int rejections = 0;
    int unsupported = 0;
    for (int iteration = 0; iteration < ITERATIONS; iteration++) {
      byte[] mutated = java.util.Arrays.copyOf(database, database.length);
      // Half the corpus aims at the header zone so rejections stay well represented; the rest
      // mutates the whole file, where most corruptions are outside F0-validated structure.
      boolean headerAimed = iteration % 2 == 0;
      int zone = headerAimed ? 64 : mutated.length;
      int mutations = 1 + random.nextInt(8);
      for (int m = 0; m < mutations; m++) {
        mutated[random.nextInt(zone)] = (byte) random.nextInt(256);
      }
      Path candidate = tempDir.resolve("fuzz-" + iteration + ".bin");
      writeQuiescent(candidate, mutated);
      try {
        FormatInspector.Report report = FormatInspector.inspect(candidate);
        successes++;
        assertTrue(report.storageVersion() == 47);
      } catch (UnsupportedFormatException failure) {
        rejections++;
        unsupported++;
      } catch (FormatException failure) {
        rejections++;
      }
      java.nio.file.Files.deleteIfExists(candidate);
    }
    // The seed corpus must exercise both outcomes to stay meaningful.
    assertTrue(successes > ITERATIONS / 10, "too few surviving inspections: " + successes);
    assertTrue(rejections > 0, "seed produced no rejections");
    assertTrue(unsupported > 0, "seed produced no unsupported-version rejections");
  }

  @Test
  @Timeout(30)
  void seededDeclaredLengthsFailBeforeAllocationOrElementReads() {
    Random random = new Random(SEED + 1);
    for (int iteration = 0; iteration < 500; iteration++) {
      int payloadBytes = random.nextInt(65);
      long stringLength =
          switch (iteration % 3) {
            case 0 -> Long.MIN_VALUE | random.nextLong();
            case 1 -> 129L + random.nextInt(1024);
            default -> payloadBytes + 1L;
          };
      byte[] stringInput = prefixed(stringLength, payloadBytes);
      assertThrows(
          FormatException.class,
          () -> FormatReader.over(stringInput).readString(128),
          "string iteration " + iteration);

      long vectorCount =
          switch (iteration % 3) {
            case 0 -> Long.MIN_VALUE | random.nextLong();
            case 1 -> 1025L + random.nextInt(1024);
            default -> payloadBytes / Long.BYTES + 1L;
          };
      byte[] vectorInput = prefixed(vectorCount, payloadBytes);
      assertThrows(
          FormatException.class,
          () -> FormatReader.over(vectorInput).readVectorCount(1024, Long.BYTES),
          "vector iteration " + iteration);
    }
  }

  private static byte[] prefixed(long declaredLength, int payloadBytes) {
    byte[] input = new byte[Long.BYTES + payloadBytes];
    for (int i = 0; i < Long.BYTES; i++) {
      input[i] = (byte) (declaredLength >>> (Byte.SIZE * i));
    }
    java.util.Arrays.fill(input, Long.BYTES, input.length, (byte) 'a');
    return input;
  }

  @Test
  @Timeout(60)
  void truncatedDatabaseFilesFailThroughTheStableDiagnostic(@TempDir Path tempDir)
      throws Exception {
    byte[] database = Fixtures.bytes("databases/fixture-db");
    Random random = new Random(SEED + 1);
    for (int iteration = 0; iteration < 200; iteration++) {
      int size = random.nextInt(database.length);
      byte[] truncated = java.util.Arrays.copyOf(database, size);
      Path candidate = tempDir.resolve("trunc-" + iteration + ".bin");
      writeQuiescent(candidate, truncated);
      try {
        assertThrows(
            FormatException.class,
            () -> FormatInspector.inspect(candidate),
            "truncation to " + size + " bytes");
      } finally {
        java.nio.file.Files.deleteIfExists(candidate);
      }
    }
  }

  /**
   * Writes a candidate whose modification time lies an hour back, as for a database written long
   * before it is inspected, so open does not wait for the checkpoint fingerprint's racy window.
   */
  private static void writeQuiescent(Path candidate, byte[] bytes) throws java.io.IOException {
    java.nio.file.Files.write(candidate, bytes);
    java.nio.file.Files.setLastModifiedTime(
        candidate,
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3_600_123));
  }
}
