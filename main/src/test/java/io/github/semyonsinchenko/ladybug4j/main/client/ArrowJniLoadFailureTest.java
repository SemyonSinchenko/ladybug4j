package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Arrow C Data JNI library is extracted into {@code java.io.tmpdir} on the first export. In a
 * JVM whose extraction directory is missing, that export fails with the stable JNI-load client
 * error naming the directory, before the consumer's stream struct is touched. The JVM is forked,
 * because a library once loaded stays loaded.
 */
class ArrowJniLoadFailureTest {

  /** The forked JVM: tries one export and prints its outcome. */
  public static final class Child {

    public static void main(String[] args) {
      try (ClientSession session =
              ClientSession.open(
                  args[0],
                  DatabaseOptions.defaultMemoryBudgetBytes(),
                  0,
                  "EAGER",
                  new String[0],
                  new String[0],
                  "",
                  0L);
          Arena arena = Arena.ofConfined()) {
        long handle = session.prepare("MATCH (b:bulk) WHERE b.id < 3 RETURN b.id", 0);
        session.run(handle);
        // struct ArrowArrayStream: four function pointers and private data, consumer-allocated.
        MemorySegment stream = arena.allocate(40, 8);
        try {
          session.exportStream(handle, stream.address());
          System.out.println("EXPORTED");
        } catch (ClientException failure) {
          System.out.println("CODE " + failure.code());
          System.out.println("MESSAGE " + failure.getMessage());
        }
        boolean untouched = true;
        for (long offset = 0; offset < 40; offset += 8) {
          untouched &= stream.get(ValueLayout.JAVA_LONG, offset) == 0;
        }
        System.out.println("UNTOUCHED " + untouched);
        session.closeResult(handle);
      }
    }
  }

  @Test
  @Timeout(120)
  void aMissingExtractionDirectoryFailsTheFirstExportWithTheNamedError(@TempDir Path scratch)
      throws Exception {
    Path missing = scratch.resolve("no-such-tmpdir");
    ForkedJvm.Outcome child =
        ForkedJvm.run(
            Child.class,
            List.of("-Djava.io.tmpdir=" + missing),
            List.of(NativeFixtures.bulkDatabase().toString()),
            90);
    String output = child.output();
    assertEquals(0, child.exitValue(), output);
    assertTrue(output.contains("CODE LBJ-main-arrow-jni-load"), output);
    assertTrue(output.contains("java.io.tmpdir '" + missing + "'"), output);
    assertTrue(output.contains("exists: false"), output);
    assertTrue(output.contains("UNTOUCHED true"), output);
  }
}
