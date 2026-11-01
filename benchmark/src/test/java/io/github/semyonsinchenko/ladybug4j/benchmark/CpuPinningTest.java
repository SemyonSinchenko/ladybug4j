package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * CPU pinning and machine facts (task 6.3 of change 102). The pinned process is a small probe JVM,
 * not a runner worker, so no runner JVM is forked.
 */
@Timeout(120)
class CpuPinningTest {

  @TempDir Path directory;

  /** Writes this JVM's available processor count as the outcome file named after {@code --out}. */
  public static final class ProcessorProbe {
    public static void main(String[] args) throws IOException {
      Files.writeString(
          Path.of(args[3]),
          "{\"availableProcessors\": " + Runtime.getRuntime().availableProcessors() + "}");
    }
  }

  private static boolean tasksetWorks() {
    try {
      ProcessWorkerLauncher.probePinning("0");
      return true;
    } catch (IllegalArgumentException unavailable) {
      return false;
    }
  }

  @Test
  void theLauncherRefusesAnyProgramButTheRunningJava() {
    for (List<String> command :
        List.of(
            List.of("sh", "-c", "sleep 60"),
            List.of("taskset", "-c", "0", "sh"),
            List.of("taskset", "-c", "0"),
            List.of("/usr/bin/java", "-version"),
            List.<String>of())) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new ProcessWorkerLauncher(command),
          command.toString());
    }
    new ProcessWorkerLauncher(List.of(ProcessWorkerLauncher.runningJava(), "-version"));
    new ProcessWorkerLauncher(List.of("taskset", "-c", "0-1", ProcessWorkerLauncher.runningJava()));
  }

  @Test
  void aPinnedProcessSeesExactlyTheListedCpus() throws IOException {
    assumeTrue(tasksetWorks(), "taskset is not installed or cannot pin on this machine");
    String cpus = Runtime.getRuntime().availableProcessors() >= 2 ? "0-1" : "0";
    List<String> command = new ArrayList<>(List.of("taskset", "-c", cpus));
    command.add(ProcessWorkerLauncher.runningJava());
    command.addAll(List.of("-Xmx64m", "-cp", System.getProperty("java.class.path")));
    command.add(ProcessorProbe.class.getName());
    ProcessWorkerLauncher launcher = new ProcessWorkerLauncher(command);
    Path outcome = directory.resolve("outcome.json");
    WorkerLauncher.Ended ended =
        launcher.launch(
            null,
            directory.resolve("spec.json"),
            outcome,
            directory.resolve("probe.log"),
            Duration.ofSeconds(60));
    assertFalse(ended.timedOut());
    assertEquals(0, ended.exitCode(), Files.readString(directory.resolve("probe.log")));
    Map<?, ?> reported = (Map<?, ?>) MiniJson.parse(Files.readString(outcome));
    assertEquals((long) CpuList.expand(cpus).size(), reported.get("availableProcessors"));
  }

  @Test
  void aFailingPinningProbeExitsTwoBeforeAnyWorker() throws IOException {
    Path queries = directory.resolve("queries.json");
    Files.writeString(
        queries,
        "{\"schema\": \"ladybug4j.benchmark-queries/1\", \"queries\": "
            + "[{\"name\": \"q\", \"cypher\": \"RETURN 1\"}]}");
    RunnerArgumentsTest.Run run =
        RunnerArgumentsTest.run(
            directory,
            "--db",
            BenchmarkWorkerTest.database().toString(),
            "--queries",
            queries.toString(),
            "--cpus",
            "65535");
    assertEquals(2, run.exitCode());
    assertTrue(run.err().contains("CPU pinning is unavailable"), run.err());
  }

  @Test
  void absentFrequencyFilesAreNull() throws IOException {
    Path cpuinfo = directory.resolve("cpuinfo");
    Files.writeString(cpuinfo, "processor\t: 0\nmodel name\t: Test CPU @ 3.00GHz\n");
    Path sys = directory.resolve("cpu");
    Files.createDirectories(sys);
    Files.writeString(sys.resolve("online"), "0-3\n");
    Map<String, Object> facts = MachineFacts.collect(cpuinfo, sys, null);
    assertEquals("Test CPU @ 3.00GHz", facts.get("cpuModel"));
    assertEquals(4, facts.get("logicalCpus"));
    assertNull(facts.get("cpus"));
    assertNull(facts.get("frequenciesKHz"));
    assertNull(facts.get("governors"));
    Map<String, Object> noCpuinfo = MachineFacts.collect(directory.resolve("absent"), sys, null);
    assertNull(noCpuinfo.get("cpuModel"));
  }

  @Test
  void exposedFrequenciesAreReadForTheListedCpus() throws IOException {
    Path sys = directory.resolve("cpu");
    for (int cpu = 0; cpu < 4; cpu++) {
      Path freq = Files.createDirectories(sys.resolve("cpu" + cpu).resolve("cpufreq"));
      Files.writeString(freq.resolve("scaling_cur_freq"), (1_000_000 + cpu) + "\n");
      Files.writeString(freq.resolve("scaling_governor"), "performance\n");
    }
    Files.writeString(sys.resolve("online"), "0-3\n");
    Map<String, Object> facts = MachineFacts.collect(directory.resolve("absent"), sys, "1,3");
    assertEquals("1,3", facts.get("cpus"));
    assertEquals(Map.of("1", 1_000_001L, "3", 1_000_003L), facts.get("frequenciesKHz"));
    assertEquals(Map.of("1", "performance", "3", "performance"), facts.get("governors"));
  }
}
