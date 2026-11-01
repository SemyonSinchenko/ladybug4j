package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The machine facts of a result document (design D10 of change 102): CPU model, logical CPU count,
 * the CPU list, and the current frequency and governor of each CPU the forks may use. A fact the
 * operating system does not expose is {@code null}.
 */
final class MachineFacts {

  static final Path PROC_CPUINFO = Path.of("/proc/cpuinfo");
  static final Path SYS_CPU = Path.of("/sys/devices/system/cpu");

  private MachineFacts() {}

  /**
   * The facts read from {@code cpuinfo} and the sysfs CPU directory {@code sysCpu}, for the CPUs of
   * {@code cpus}, or every online CPU when it is null.
   */
  static Map<String, Object> collect(Path cpuinfo, Path sysCpu, String cpus) {
    List<Integer> online = online(sysCpu);
    List<Integer> used = cpus != null ? CpuList.expand(cpus) : online;
    Map<String, Object> facts = new LinkedHashMap<>();
    facts.put("cpuModel", cpuModel(cpuinfo));
    facts.put("logicalCpus", online.size());
    facts.put("cpus", cpus);
    facts.put("frequenciesKHz", perCpu(sysCpu, used, "scaling_cur_freq", true));
    facts.put("governors", perCpu(sysCpu, used, "scaling_governor", false));
    return facts;
  }

  private static List<Integer> online(Path sysCpu) {
    String list = read(sysCpu.resolve("online"));
    if (list != null) {
      try {
        return CpuList.expand(list);
      } catch (IllegalArgumentException unreadable) {
        // Fall through to the JVM's count.
      }
    }
    List<Integer> cpus = new ArrayList<>();
    for (int cpu = 0; cpu < Runtime.getRuntime().availableProcessors(); cpu++) {
      cpus.add(cpu);
    }
    return cpus;
  }

  private static String cpuModel(Path cpuinfo) {
    String text = read(cpuinfo);
    if (text == null) {
      return null;
    }
    for (String line : text.split("\n")) {
      if (line.startsWith("model name")) {
        int colon = line.indexOf(':');
        return colon < 0 ? null : line.substring(colon + 1).strip();
      }
    }
    return null;
  }

  /** {@code cpu<N>/cpufreq/<file>} per CPU, or null when no CPU exposes it. */
  private static Map<String, Object> perCpu(
      Path sysCpu, List<Integer> cpus, String file, boolean numeric) {
    Map<String, Object> values = new LinkedHashMap<>();
    boolean any = false;
    for (int cpu : cpus) {
      String text = read(sysCpu.resolve("cpu" + cpu).resolve("cpufreq").resolve(file));
      Object value = text;
      if (text != null && numeric) {
        try {
          value = Long.parseLong(text);
        } catch (NumberFormatException unreadable) {
          value = null;
        }
      }
      any |= value != null;
      values.put(Integer.toString(cpu), value);
    }
    return any ? values : null;
  }

  private static String read(Path file) {
    try {
      return Files.readString(file, StandardCharsets.UTF_8).strip();
    } catch (IOException | SecurityException absent) {
      return null;
    }
  }
}
