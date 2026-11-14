package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The scheduling facts of this process from Linux {@code procfs} (change 124.10, design D4; change
 * 124.11, design D5): voluntary and involuntary context switches summed over every thread in {@code
 * /proc/self/task/<tid>/status}, and minor and major page faults from {@code /proc/self/stat}. A
 * fact whose source is missing or unreadable is null, never zero. A thread that ends between the
 * listing and the read of its status is skipped, and {@code threadsRead} says how many were read.
 */
final class ProcessFacts {

  static final Path PROC_TASKS = Path.of("/proc/self/task");
  static final Path PROC_STAT = Path.of("/proc/self/stat");

  // Fields of /proc/<pid>/stat after the parenthesized command name, counted from field 3 (state).
  private static final int MINOR_FAULTS_AFTER_COMMAND = 7;
  private static final int MAJOR_FAULTS_AFTER_COMMAND = 9;

  private ProcessFacts() {}

  /**
   * One reading of the counters. {@code threads} maps each thread read to its voluntary and
   * involuntary switches, so that {@link #since} counts every thread from its own earlier reading;
   * it is null, like the switch totals and {@code threadsRead}, when the task list is unreadable.
   */
  record Counters(
      Long voluntaryContextSwitches,
      Long involuntaryContextSwitches,
      Long minorPageFaults,
      Long majorPageFaults,
      Integer threadsRead,
      Map<Long, long[]> threads) {

    /**
     * {@code this - earlier} per counter; null where either reading is null. Each thread of this
     * reading contributes its switches since its earlier reading, or all of them when it started
     * later; a thread that ended in between contributes nothing.
     */
    Counters since(Counters earlier) {
      Long voluntary = null;
      Long involuntary = null;
      if (threads != null && earlier.threads != null) {
        long voluntarySum = 0;
        long involuntarySum = 0;
        for (Map.Entry<Long, long[]> thread : threads.entrySet()) {
          long[] before = earlier.threads.getOrDefault(thread.getKey(), new long[2]);
          voluntarySum += thread.getValue()[0] - before[0];
          involuntarySum += thread.getValue()[1] - before[1];
        }
        voluntary = voluntarySum;
        involuntary = involuntarySum;
      }
      return new Counters(
          voluntary,
          involuntary,
          minus(minorPageFaults, earlier.minorPageFaults),
          minus(majorPageFaults, earlier.majorPageFaults),
          threadsRead,
          null);
    }

    /** Puts the counters and the number of threads read into {@code json}. */
    void putInto(Map<String, Object> json) {
      json.put("voluntaryContextSwitches", voluntaryContextSwitches);
      json.put("involuntaryContextSwitches", involuntaryContextSwitches);
      json.put("minorPageFaults", minorPageFaults);
      json.put("majorPageFaults", majorPageFaults);
      json.put("threadsRead", threadsRead);
    }

    private static Long minus(Long later, Long earlier) {
      return later == null || earlier == null ? null : later - earlier;
    }
  }

  /** Reads the counters of this process. */
  static Counters read() {
    return read(PROC_TASKS, PROC_STAT);
  }

  /**
   * Reads the counters from a {@code task} directory of per-thread {@code status} files and a
   * {@code stat} file in the {@code procfs} format.
   */
  static Counters read(Path tasks, Path stat) {
    Long[] faults = pageFaults(stat);
    Map<Long, long[]> threads = threadSwitches(tasks);
    if (threads == null) {
      return new Counters(null, null, faults[0], faults[1], null, null);
    }
    long voluntary = 0;
    long involuntary = 0;
    for (long[] switches : threads.values()) {
      voluntary += switches[0];
      involuntary += switches[1];
    }
    return new Counters(voluntary, involuntary, faults[0], faults[1], threads.size(), threads);
  }

  /**
   * Each readable thread's voluntary and involuntary switches; null when the list is unreadable.
   */
  private static Map<Long, long[]> threadSwitches(Path tasks) {
    List<Path> entries;
    try (Stream<Path> listing = Files.list(tasks)) {
      entries = listing.toList();
    } catch (IOException | RuntimeException absent) {
      return null;
    }
    Map<Long, long[]> threads = new LinkedHashMap<>();
    for (Path entry : entries) {
      long[] switches = statusSwitches(entry.resolve("status"));
      if (switches != null) {
        try {
          threads.put(Long.parseLong(entry.getFileName().toString()), switches);
        } catch (NumberFormatException notAThread) {
          // Only numeric entries are threads.
        }
      }
    }
    return threads;
  }

  /** The two switch counters of one {@code status} file; null when it vanished or lacks them. */
  private static long[] statusSwitches(Path status) {
    Long voluntary = null;
    Long involuntary = null;
    try {
      for (String line : Files.readAllLines(status)) {
        int colon = line.indexOf(':');
        if (colon < 0) {
          continue;
        }
        String name = line.substring(0, colon);
        if (name.equals("voluntary_ctxt_switches")) {
          voluntary = Long.parseLong(line.substring(colon + 1).strip());
        } else if (name.equals("nonvoluntary_ctxt_switches")) {
          involuntary = Long.parseLong(line.substring(colon + 1).strip());
        }
      }
    } catch (IOException | RuntimeException vanished) {
      return null;
    }
    return voluntary == null || involuntary == null ? null : new long[] {voluntary, involuntary};
  }

  /** Minor and major faults; both null when the file is missing or malformed. */
  private static Long[] pageFaults(Path stat) {
    try {
      String text = Files.readString(stat);
      // The command name may contain spaces and parentheses; the fields follow its last ')'.
      String[] after = text.substring(text.lastIndexOf(')') + 1).strip().split("\\s+");
      return new Long[] {
        Long.parseLong(after[MINOR_FAULTS_AFTER_COMMAND]),
        Long.parseLong(after[MAJOR_FAULTS_AFTER_COMMAND])
      };
    } catch (IOException | RuntimeException absent) {
      return new Long[] {null, null};
    }
  }
}
