package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 121 primary keys of the native {@code index-int-keys-db}: a SERIAL key's equality filter
 * reads the native primary-key index, and a narrow key without a readable index scans and returns
 * native's row, in every mode and worker count of {@link IntegerWidthQueriesTest}.
 */
@Timeout(600)
class SerialKeyIndexLookupTest {

  private static final Path KEYS = NativeFixtures.path("indexes/index-int-keys-db");

  @Test
  void aSerialPrimaryKeyLookupReadsTheNativeIndex() {
    IntegerWidthQueriesTest.assertRows(
        KEYS,
        "MATCH (n:T) WHERE n.id = 3 RETURN n.id, n.v",
        List.of(IntegerWidthQueriesTest.row(BigInteger.valueOf(3), BigInteger.valueOf(3))));
    try (Database database =
        IntegerWidthQueriesTest.open(KEYS, CodegenOptions.Mode.INTERPRETED, 1)) {
      String profile =
          IntegerWidthQueriesTest.run(
                  database, "MATCH (n:T) WHERE n.id = 3 RETURN n.id", QueryParameters.empty())
              .profile();
      assertTrue(profile.contains("indexMode=NATIVE"), profile);
    }
    // A narrow key has no readable index; the filter returns native's row.
    IntegerWidthQueriesTest.assertRows(
        KEYS,
        "MATCH (n:N16) WHERE n.id = -350 RETURN n.v",
        List.of(IntegerWidthQueriesTest.row(BigInteger.valueOf(150))));
    IntegerWidthQueriesTest.assertRows(
        KEYS,
        "MATCH (n:U32) WHERE n.id = CAST(4294966245 AS UINT32) RETURN n.v",
        List.of(IntegerWidthQueriesTest.row(BigInteger.valueOf(150))));
  }
}
