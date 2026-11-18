package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Enables {@code perf stat} counters only around a fork's measured executions (change 135.1): with
 * the system property {@code ladybug4j.bench.perfControl=<control fifo>,<ack fifo>}, the worker
 * writes {@code enable} before and {@code disable} after the measured window, each acknowledged, to
 * a {@code perf stat --delay=-1 --control fifo:<control>,<ack>} that runs the benchmark. Outside
 * the timed executions; without the property it does nothing.
 */
final class PerfControl implements AutoCloseable {

  static final String PROPERTY = "ladybug4j.bench.perfControl";

  private final Writer control;
  private final BufferedReader ack;

  private PerfControl(Writer control, BufferedReader ack) {
    this.control = control;
    this.ack = ack;
  }

  /** The control of this process, or {@code null} when the property is absent. */
  static PerfControl fromSystemProperty() {
    String value = System.getProperty(PROPERTY);
    if (value == null || value.isBlank()) {
      return null;
    }
    String[] fifos = value.split(",", 2);
    if (fifos.length != 2) {
      throw new IllegalArgumentException(PROPERTY + " must be <control fifo>,<ack fifo>");
    }
    try {
      Writer control = Files.newBufferedWriter(Path.of(fifos[0]), StandardCharsets.US_ASCII);
      BufferedReader ack = Files.newBufferedReader(Path.of(fifos[1]), StandardCharsets.US_ASCII);
      return new PerfControl(control, ack);
    } catch (IOException failure) {
      throw new UncheckedIOException("cannot open the perf control fifos " + value, failure);
    }
  }

  void enable() {
    command("enable");
  }

  void disable() {
    command("disable");
  }

  private void command(String command) {
    try {
      control.write(command + "\n");
      control.flush();
      // perf terminates each acknowledgement with a NUL after the newline.
      String reply = ack.readLine();
      if (reply != null) {
        reply = reply.replace("\u0000", "");
      }
      if (reply == null || !reply.startsWith("ack")) {
        throw new IllegalStateException("perf did not acknowledge " + command + ": " + reply);
      }
    } catch (IOException failure) {
      throw new UncheckedIOException("perf control " + command, failure);
    }
  }

  @Override
  public void close() {
    try {
      control.close();
      ack.close();
    } catch (IOException failure) {
      throw new UncheckedIOException("closing the perf control fifos", failure);
    }
  }
}
