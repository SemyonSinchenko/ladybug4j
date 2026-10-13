package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainPlaceholdersTest {

  @Test
  void writePathFailsBeforeAnySideEffect(@TempDir Path tempDir) throws Exception {
    // Observable durable-ID, file-access, and publication probes: the directory must stay
    // untouched and no result may be fabricated.
    Path databaseFile = tempDir.resolve("db");
    Files.createFile(databaseFile);
    byte[] before = Files.readAllBytes(databaseFile);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> WritePath.write("CREATE NODE TABLE t(id INT64)", tempDir));
    assertEquals("LBJ-main-write-path", failure.diagnosticId());
    assertEquals("WritePath", failure.contract());
    assertFalse(Files.exists(tempDir.resolve("t")));
    assertArrayEquals(before, Files.readAllBytes(databaseFile));
  }

  @Test
  void ddlExecutionFailsBeforeAnySideEffect(@TempDir Path tempDir) throws Exception {
    Path databaseFile = tempDir.resolve("db");
    Files.createFile(databaseFile);
    byte[] before = Files.readAllBytes(databaseFile);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> DdlExecution.execute("DROP NODE TABLE t", tempDir));
    assertEquals("LBJ-main-ddl-execution", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("DdlExecution"));
    assertArrayEquals(before, Files.readAllBytes(databaseFile));
  }
}
