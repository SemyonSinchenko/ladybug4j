package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.Limit;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.Skip;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.PathPropertyProbe;
import java.util.List;

/**
 * The probe passes of one pipeline over spilled join tables, shared by {@link Task} and the root
 * pipeline's {@link StreamingTask}: which join drives passes, how many there are, and the steps
 * between two passes. The pipeline's own task runs the passes one after another.
 *
 * @param passes the number of passes, at least 1
 * @param driver the table whose partitions the passes load, or {@code null} for one pass
 */
public record ProbePasses(int passes, HashTable driver) {

  private static final ProbePasses ONE = new ProbePasses(1, null);

  /**
   * Plans the probe passes of every spilled join probed in {@code pipeline}, before its shared
   * states exist: the first probe over a repeatable source, with no {@code LIMIT} or {@code SKIP}
   * below it, may drive passes; every other one loads its whole table. {@code sinkWorkers} is the
   * number of spillable sink consumers the room must leave, 0 for a sink that does not spill.
   *
   * @throws QueryExecutionException when a table cannot be planned, naming the probing operator
   */
  public static ProbePasses plan(
      Pipeline pipeline, ExecutionContext context, boolean repeatable, int sinkWorkers) {
    boolean limited = false;
    ProbePasses planned = ONE;
    for (PhysicalOperator operator : pipeline.operators()) {
      if (operator instanceof Limit || operator instanceof Skip) {
        limited = true;
      }
      if (!(operator instanceof HashJoinProbe probe)) {
        // An intersect or path-property probe never drives passes.
        loadWhole(pipeline, context, operator, sinkWorkers);
        continue;
      }
      HashTable table = (HashTable) context.sharedState(probe.build().id());
      if (!table.awaitsProbePlan()) {
        continue;
      }
      boolean drive = planned.driver == null && repeatable && !limited;
      int count;
      try {
        count = table.planProbe(pipeline.id(), drive, sinkWorkers);
      } catch (RuntimeException | Error failure) {
        throw wrap(failure, probe.id(), pipeline);
      }
      if (count > 1) {
        planned = new ProbePasses(count, table);
      }
    }
    return planned;
  }

  /** Loads the whole table of each spilled build {@code operator} reads, other than a join's. */
  private static void loadWhole(
      Pipeline pipeline, ExecutionContext context, PhysicalOperator operator, int sinkWorkers) {
    for (HashJoinBuild build : wholeLoadedBuilds(operator)) {
      HashTable table = (HashTable) context.sharedState(build.id());
      if (!table.awaitsProbePlan()) {
        continue;
      }
      try {
        table.planProbe(pipeline.id(), false, sinkWorkers);
      } catch (RuntimeException | Error failure) {
        throw wrap(failure, operator.id(), pipeline);
      }
    }
  }

  /**
   * The builds an intersect or a path-property probe reads: spilled join tables those operators
   * read back whole, as they run no probe passes; none for any other operator.
   */
  static List<HashJoinBuild> wholeLoadedBuilds(PhysicalOperator operator) {
    return switch (operator) {
      case Intersect intersect -> intersect.builds();
      case PathPropertyProbe probe -> probe.builds();
      default -> List.of();
    };
  }

  /**
   * Ends pass {@code pass} at the pipeline's sink.
   *
   * @throws QueryExecutionException naming the sink when its shared state fails
   */
  public void endPass(Pipeline pipeline, ExecutionContext context) {
    try {
      context.sharedState(pipeline.sink().id()).passEnded();
    } catch (RuntimeException | Error failure) {
      throw wrap(failure, pipeline.sink().id(), pipeline);
    }
  }

  /**
   * Starts pass {@code pass}: the source gets a fresh shared state and the driving join loads the
   * pass's partitions.
   *
   * @throws QueryExecutionException naming the source when either fails
   */
  public void startPass(Pipeline pipeline, ExecutionContext context, int pass) {
    PhysicalOperator source = pipeline.source();
    try {
      OperatorSharedState previous = context.sharedState(source.id());
      context.installSharedState(source.id(), source.createSharedState(context));
      RuntimeException closeFailure = Cleanup.close(previous, null);
      if (closeFailure != null) {
        throw closeFailure;
      }
      driver.loadProbePass(pass);
    } catch (RuntimeException | Error failure) {
      throw wrap(failure, source.id(), pipeline);
    }
  }

  private static QueryExecutionException wrap(
      Throwable failure, int operatorId, Pipeline pipeline) {
    return failure instanceof QueryExecutionException execution
        ? execution
        : QueryExecutionException.failed(failure, operatorId, pipeline.id());
  }
}
