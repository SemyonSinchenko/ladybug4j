package io.github.semyonsinchenko.ladybug4j.optimizer;

import java.util.List;
import java.util.Objects;

/**
 * The deterministic record of one optimization (design D11): the statistics state, then every pass
 * in order with its status, whether it changed the plan, and one reason line per decision it took
 * or declined.
 *
 * <p>Lifetime: immutable diagnostics ({@code IMMUTABLE_PLAN}).
 */
public final class OptimizerTrace {

  /** One pass of the sequence, 1-based {@code position}. */
  public record Entry(
      int position,
      String name,
      boolean nativePass,
      OptimizerPass.Status status,
      boolean changed,
      List<String> reasons) {

    public Entry {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(status, "status");
      reasons = List.copyOf(reasons);
    }
  }

  private final String statisticsState;
  private final List<Entry> entries;

  OptimizerTrace(String statisticsState, List<Entry> entries) {
    this.statisticsState = Objects.requireNonNull(statisticsState, "statisticsState");
    this.entries = List.copyOf(entries);
  }

  public String statisticsState() {
    return statisticsState;
  }

  public List<Entry> entries() {
    return entries;
  }

  /**
   * The statistics line, then {@code <n> <Name> IMPLEMENTED|PLACEHOLDER changed|unchanged} per
   * pass, each reason indented below its pass.
   */
  public String render() {
    StringBuilder out = new StringBuilder(statisticsState).append('\n');
    for (Entry entry : entries) {
      out.append(entry.position())
          .append(' ')
          .append(entry.name())
          .append(' ')
          .append(entry.status())
          .append(entry.changed() ? " changed" : " unchanged")
          .append('\n');
      for (String reason : entry.reasons()) {
        out.append("    ").append(reason).append('\n');
      }
    }
    return out.toString();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof OptimizerTrace that
        && statisticsState.equals(that.statisticsState)
        && entries.equals(that.entries);
  }

  @Override
  public int hashCode() {
    return 31 * statisticsState.hashCode() + entries.hashCode();
  }

  @Override
  public String toString() {
    return render();
  }
}
