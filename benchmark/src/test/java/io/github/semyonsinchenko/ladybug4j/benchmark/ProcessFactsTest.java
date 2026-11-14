package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The process scheduling facts of change 124.10 (design D4) from procfs-format files, with context
 * switches summed over every thread (change 124.11, design D5).
 */
class ProcessFactsTest {

  @TempDir Path directory;

  @Test
  void countersSumEveryThreadAndReadTheFaultsFromStat() throws IOException {
    Path tasks = directory.resolve("task");
    thread(tasks, 4242, 123, 45);
    thread(tasks, 4250, 7, 5);
    Path stat = directory.resolve("stat");
    // The command name holds a space and a parenthesis; minflt is field 10, majflt field 12.
    Files.writeString(stat, "4242 (odd) name) S 1 4242 4242 0 -1 4194560 9876 0 54 0 7 3\n");
    ProcessFacts.Counters counters = ProcessFacts.read(tasks, stat);
    assertEquals(130L, counters.voluntaryContextSwitches(), "voluntary over both threads");
    assertEquals(50L, counters.involuntaryContextSwitches(), "involuntary over both threads");
    assertEquals(9876L, counters.minorPageFaults());
    assertEquals(54L, counters.majorPageFaults());
    assertEquals(2, counters.threadsRead());

    // Later: thread 4242 switched more, 4250 ended, and 4260 started.
    Files.delete(tasks.resolve("4250").resolve("status"));
    Files.delete(tasks.resolve("4250"));
    thread(tasks, 4242, 130, 46);
    thread(tasks, 4260, 3, 1);
    Files.writeString(stat, "4242 (odd) name) S 1 4242 4242 0 -1 4194560 9900 0 55 0 7 3\n");
    ProcessFacts.Counters since = ProcessFacts.read(tasks, stat).since(counters);
    assertEquals(10L, since.voluntaryContextSwitches(), "7 of 4242 and 3 of the new thread");
    assertEquals(2L, since.involuntaryContextSwitches());
    assertEquals(24L, since.minorPageFaults());
    assertEquals(1L, since.majorPageFaults());
    assertEquals(2, since.threadsRead());
  }

  @Test
  void aThreadThatVanishesWhileReadingIsSkipped() throws IOException {
    Path tasks = directory.resolve("task");
    thread(tasks, 10, 4, 2);
    // Listed, but its status is gone: the thread ended between the listing and the read.
    Files.createDirectories(tasks.resolve("11"));
    ProcessFacts.Counters counters = ProcessFacts.read(tasks, directory.resolve("no-stat"));
    assertEquals(4L, counters.voluntaryContextSwitches());
    assertEquals(2L, counters.involuntaryContextSwitches());
    assertEquals(1, counters.threadsRead(), "only the thread whose status was read");
  }

  @Test
  void aMissingSourceIsAbsentNotZero() {
    ProcessFacts.Counters counters =
        ProcessFacts.read(directory.resolve("no-task"), directory.resolve("no-stat"));
    Map<String, Object> json = new LinkedHashMap<>();
    counters.putInto(json);
    assertEquals(5, json.size());
    for (Object value : json.values()) {
      assertNull(value);
    }
    ProcessFacts.Counters known =
        new ProcessFacts.Counters(1L, 1L, 1L, 1L, 1, Map.of(1L, new long[] {1, 1}));
    ProcessFacts.Counters since = known.since(counters);
    assertNull(since.voluntaryContextSwitches());
    assertNull(since.involuntaryContextSwitches());
    assertNull(since.minorPageFaults());
    assertNull(since.majorPageFaults());
  }

  @Test
  void aMalformedStatIsAbsent() throws IOException {
    Path stat = directory.resolve("stat");
    Files.writeString(stat, "4242 (java) S 1\n");
    ProcessFacts.Counters counters = ProcessFacts.read(directory.resolve("no-task"), stat);
    assertNull(counters.minorPageFaults());
    assertNull(counters.majorPageFaults());
  }

  @Test
  void anotherThreadOfThisProcessIsCounted() throws InterruptedException {
    if (!Files.isDirectory(ProcessFacts.PROC_TASKS)) {
      return;
    }
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread other =
        new Thread(
            () -> {
              started.countDown();
              try {
                release.await(30, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            });
    other.start();
    try {
      assertTrue(started.await(30, TimeUnit.SECONDS));
      ProcessFacts.Counters counters = ProcessFacts.read();
      assertTrue(counters.threadsRead() >= 2, "the main and the other thread: " + counters);
      assertTrue(counters.voluntaryContextSwitches() > 0, counters.toString());
    } finally {
      release.countDown();
      other.join(30_000);
    }
  }

  private static void thread(Path tasks, long tid, long voluntary, long involuntary)
      throws IOException {
    Path status = tasks.resolve(Long.toString(tid)).resolve("status");
    Files.createDirectories(status.getParent());
    Files.writeString(
        status,
        "Name:\tjava\nvoluntary_ctxt_switches:\t"
            + voluntary
            + "\nnonvoluntary_ctxt_switches:\t"
            + involuntary
            + "\n");
  }
}
