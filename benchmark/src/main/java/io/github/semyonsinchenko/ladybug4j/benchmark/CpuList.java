package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** The Linux CPU list syntax of {@code taskset -c} and sysfs, such as {@code 0-3,8}. */
final class CpuList {

  /** A bound far above any machine, so a typo cannot expand into a huge list. */
  private static final int MAX_CPU = 65_535;

  private CpuList() {}

  /**
   * Returns {@code list} unchanged when it is a valid CPU list.
   *
   * @throws IllegalArgumentException naming the malformed list
   */
  static String validate(String list) {
    expand(list);
    return list;
  }

  /**
   * The CPUs of {@code list}, ascending and without repeats.
   *
   * @throws IllegalArgumentException for a malformed list
   */
  static List<Integer> expand(String list) {
    TreeSet<Integer> cpus = new TreeSet<>();
    for (String part : list.strip().split(",", -1)) {
      int dash = part.indexOf('-');
      int first;
      int last;
      try {
        first = Integer.parseInt(dash < 0 ? part : part.substring(0, dash));
        last = dash < 0 ? first : Integer.parseInt(part.substring(dash + 1));
      } catch (NumberFormatException malformed) {
        throw invalid(list);
      }
      if (first < 0 || last < first || last > MAX_CPU) {
        throw invalid(list);
      }
      for (int cpu = first; cpu <= last; cpu++) {
        cpus.add(cpu);
      }
    }
    return new ArrayList<>(cpus);
  }

  private static IllegalArgumentException invalid(String list) {
    return new IllegalArgumentException(
        "--cpus needs a CPU list such as 0-3 or 0-3,8; got '" + list + "'");
  }
}
