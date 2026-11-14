package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The process scheduling facts of change 124.10 (design D4) from procfs-format files. */
class ProcessFactsTest {

  @TempDir Path directory;

  @Test
  void countersAreReadFromStatusAndStat() throws IOException {
    Path status = directory.resolve("status");
    Files.writeString(
        status,
        "Name:\tjava\nThreads:\t41\nvoluntary_ctxt_switches:\t123\n"
            + "nonvoluntary_ctxt_switches:\t45\n");
    Path stat = directory.resolve("stat");
    // The command name holds a space and a parenthesis; minflt is field 10, majflt field 12.
    Files.writeString(stat, "4242 (odd) name) S 1 4242 4242 0 -1 4194560 9876 0 54 0 7 3\n");
    ProcessFacts.Counters counters = ProcessFacts.read(status, stat);
    assertEquals(new ProcessFacts.Counters(123L, 45L, 9876L, 54L), counters, "the four counters");
    ProcessFacts.Counters earlier = new ProcessFacts.Counters(100L, 40L, 9000L, 50L);
    assertEquals(new ProcessFacts.Counters(23L, 5L, 876L, 4L), counters.since(earlier));
  }

  @Test
  void aMissingSourceIsAbsentNotZero() {
    ProcessFacts.Counters counters =
        ProcessFacts.read(directory.resolve("no-status"), directory.resolve("no-stat"));
    Map<String, Object> json = new LinkedHashMap<>();
    counters.putInto(json);
    assertEquals(4, json.size());
    for (Object value : json.values()) {
      assertNull(value);
    }
    ProcessFacts.Counters known = new ProcessFacts.Counters(1L, 1L, 1L, 1L);
    assertEquals(new ProcessFacts.Counters(null, null, null, null), known.since(counters));
  }

  @Test
  void aMalformedStatIsAbsent() throws IOException {
    Path stat = directory.resolve("stat");
    Files.writeString(stat, "4242 (java) S 1\n");
    ProcessFacts.Counters counters = ProcessFacts.read(directory.resolve("no-status"), stat);
    assertNull(counters.minorPageFaults());
    assertNull(counters.majorPageFaults());
  }
}
