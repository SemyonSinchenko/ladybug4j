package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class StringFixtureCoverageTest {
  private static final Path ROOT = Path.of("../fixtures/native-v47/string-kernels").normalize();

  @Test
  void manifestCoversEveryRequiredCaseAndCommittedFilesMatchHashes() throws Exception {
    String manifest = Files.readString(ROOT.resolve("string-kernel-manifest.json"));
    for (String required :
        List.of(
            "ascii",
            "multibyte",
            "empty",
            "null",
            "long",
            "page-crossing-dictionary",
            "adversarial-repeated-prefix",
            "equals",
            "contains-empty-needle",
            "contains-over-length",
            "native-hashes",
            "invalid-utf8-pure-jvm")) {
      assertTrue(manifest.contains("\"" + required + "\": true"), required);
    }
    assertManifestHash(manifest, "string-kernel-db");
    assertManifestHash(manifest, "oracle-queries.txt");
    String oracle = Files.readString(ROOT.resolve("oracle-queries.txt"));
    assertTrue(oracle.contains("EQUALS"));
    assertTrue(oracle.contains("HASH"));
    assertTrue(manifest.contains("\"contains\""));
  }

  private static void assertManifestHash(String manifest, String file) throws Exception {
    String marker = "\"" + file + "\": {";
    int entry = manifest.indexOf(marker);
    assertTrue(entry >= 0, file);
    int hashAt = manifest.indexOf("\"sha256\": \"", entry) + 11;
    String expected = manifest.substring(hashAt, hashAt + 64);
    assertTrue(expected.equals(sha256(ROOT.resolve(file))), file);
  }

  private static String sha256(Path path) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path)));
  }
}
