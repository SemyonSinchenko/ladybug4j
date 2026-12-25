package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.IterativeSink;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import java.util.List;

/**
 * Native {@code CountRelTable} ({@code src/processor/operator/scan/count_rel_table.cpp}): the
 * keyless {@code COUNT(*)} of one unfiltered extension from a property-free node scan, counted as
 * the sum of the bound nodes' visible degrees over the operator's relationship tables instead of
 * enumerated. Degrees come from CSR list lengths through {@link CountChainRuntime#degreeSum},
 * parallel by morsels of bound offsets, where native scans the tables on one thread. The result is
 * one non-null row, {@code 0} for empty tables.
 *
 * <p>It is an {@link IterativeSink}: the coordinator drives one level per relationship table, then
 * writes the count into a {@link CountRow} that a {@link FactorizedTableScan} feeds to the next
 * pipeline, as {@link CountExtendChain} does.
 *
 * <p>Lifetime: immutable plan prototype ({@code IMMUTABLE_PLAN}); the count row is per execution.
 */
public final class CountRelTable implements IterativeSink, RowBufferSource {

  private final int id;
  private final List<CountChainRuntime.Hop> hops;
  private final List<VectorLayout> layouts;
  private final List<String> names;
  private final String description;
  private final int hash;

  public CountRelTable(
      int id,
      List<CountChainRuntime.Hop> hops,
      VectorLayout countLayout,
      String countName,
      String description) {
    this.id = id;
    this.hops = List.copyOf(hops);
    this.layouts = List.of(countLayout);
    this.names = List.of(countName);
    this.description = description;
    this.hash = 31 * id + PhysicalOperatorType.COUNT_REL_TABLE.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.COUNT_REL_TABLE;
  }

  @Override
  public String describe() {
    return description;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new CountRow(this, layouts, names, context);
  }

  @Override
  public void iterate(LevelRunner runner) {
    CountRow row = (CountRow) runner.execution().sharedState(id);
    long count = new CountChainRuntime(runner).degreeSum(hops);
    WorkerContext coordinator = runner.worker(0);
    row.write(count, coordinator.governor(), coordinator.scope());
    runner.execution().profile().add(QueryProfile.Metric.OUTPUT_ROWS, id, 1);
  }

  @Override
  public PhysicalOperator producer() {
    return this;
  }

  @Override
  public List<VectorLayout> layouts() {
    return layouts;
  }

  @Override
  public List<String> names() {
    return names;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
