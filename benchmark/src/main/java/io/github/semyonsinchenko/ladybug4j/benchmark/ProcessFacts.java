package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The scheduling facts of this process from Linux {@code procfs} (change 124.10, design D4):
 * voluntary and involuntary context switches from {@code /proc/self/status}, and minor and major
 * page faults from {@code /proc/self/stat}. A fact whose source is missing or unreadable is null,
 * never zero.
 */
final class ProcessFacts {

  static final Path PROC_STATUS = Path.of("/proc/self/status");
  static final Path PROC_STAT = Path.of("/proc/self/stat");

  // Fields of /proc/<pid>/stat after the parenthesized command name, counted from field 3 (state).
  private static final int MINOR_FAULTS_AFTER_COMMAND = 7;
  private static final int MAJOR_FAULTS_AFTER_COMMAND = 9;

  private ProcessFacts() {}

  /** One reading of the four counters. */
  record Counters(
      Long voluntaryContextSwitches,
      Long involuntaryContextSwitches,
      Long minorPageFaults,
      Long majorPageFaults) {

    /** {@code this - earlier} per counter; null where either reading is null. */
    Counters since(Counters earlier) {
      return new Counters(
          minus(voluntaryContextSwitches, earlier.voluntaryContextSwitches),
          minus(involuntaryContextSwitches, earlier.involuntaryContextSwitches),
          minus(minorPageFaults, earlier.minorPageFaults),
          minus(majorPageFaults, earlier.majorPageFaults));
    }

    /** Puts the four counters into {@code json} under their record names. */
    void putInto(Map<String, Object> json) {
      json.put("voluntaryContextSwitches", voluntaryContextSwitches);
      json.put("involuntaryContextSwitches", involuntaryContextSwitches);
      json.put("minorPageFaults", minorPageFaults);
      json.put("majorPageFaults", majorPageFaults);
    }

    private static Long minus(Long later, Long earlier) {
      return later == null || earlier == null ? null : later - earlier;
    }
  }

  /** Reads the counters of this process. */
  static Counters read() {
    return read(PROC_STATUS, PROC_STAT);
  }

  /** Reads the counters from {@code status} and {@code stat} files in the {@code procfs} format. */
  static Counters read(Path status, Path stat) {
    Map<String, Long> fields = statusFields(status);
    Long[] faults = pageFaults(stat);
    return new Counters(
        fields.get("voluntary_ctxt_switches"),
        fields.get("nonvoluntary_ctxt_switches"),
        faults[0],
        faults[1]);
  }

  private static Map<String, Long> statusFields(Path status) {
    Map<String, Long> fields = new LinkedHashMap<>();
    try {
      for (String line : Files.readAllLines(status)) {
        int colon = line.indexOf(':');
        if (colon < 0) {
          continue;
        }
        String name = line.substring(0, colon);
        if (name.equals("voluntary_ctxt_switches") || name.equals("nonvoluntary_ctxt_switches")) {
          fields.put(name, Long.parseLong(line.substring(colon + 1).strip()));
        }
      }
    } catch (IOException | RuntimeException absent) {
      return Map.of();
    }
    return fields;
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
