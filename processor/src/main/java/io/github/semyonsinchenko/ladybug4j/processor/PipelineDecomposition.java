package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Cuts a mapped operator tree into pipelines exactly at sinks and orders them, dependencies and
 * mask producers first: native {@code decomposePlanIntoTask}. One instance serves one mapping.
 */
final class PipelineDecomposition {
  private final List<PhysicalOperator> operators;
  private final Map<PhysicalOperator, PipelineLayout> sinkLayouts;
  private final Map<PhysicalOperator, Set<Integer>> inputFlatChunks;
  private final Map<PhysicalOperator, PhysicalOperator> iterativeDependencies;
  private final Map<Integer, Draft> drafts = new LinkedHashMap<>();

  PipelineDecomposition(
      List<PhysicalOperator> operators,
      Map<PhysicalOperator, PipelineLayout> sinkLayouts,
      Map<PhysicalOperator, Set<Integer>> inputFlatChunks,
      Map<PhysicalOperator, PhysicalOperator> iterativeDependencies) {
    this.operators = operators;
    this.sinkLayouts = sinkLayouts;
    this.inputFlatChunks = inputFlatChunks;
    this.iterativeDependencies = iterativeDependencies;
  }

  /** One pipeline before ordering: its chain, structural dependencies, and mask producers. */
  private static final class Draft {
    final PhysicalOperator sink;
    final List<PhysicalOperator> chain;
    final List<Draft> dependencies = new ArrayList<>();
    final List<Draft> maskProducers = new ArrayList<>();
    Pipeline pipeline;
    boolean visiting;

    Draft(PhysicalOperator sink, List<PhysicalOperator> chain) {
      this.sink = sink;
      this.chain = chain;
    }
  }

  /**
   * Cuts the tree at sinks, adds the mask edges (a target's pipeline depends on its masker's), and
   * orders the pipelines by a depth-first walk that visits mask producers first, then structural
   * dependencies in native order. For probe-to-build SIP this schedules the probe side's accumulate
   * collector before the build side's own dependencies, as native schedules the join's third child
   * first.
   *
   * <p>A resolved masker's pipeline ends at its join's build sink or accumulate collector, and its
   * targets lie in the opposite subtree of that join, so a mask edge never joins a pipeline to
   * itself or closes a cycle; either would be a mapper defect, reported as an invariant violation.
   */
  List<Pipeline> pipelines(PhysicalOperator rootSink) {
    Draft[] owner = new Draft[operators.size()];
    drafts.clear();
    Draft root = draft(rootSink, owner);
    for (PhysicalOperator operator : operators) {
      if (!(operator instanceof SemiMasker masker)) {
        continue;
      }
      Draft producer = owner[masker.id()];
      if (producer == null) {
        throw new PlannerInvariantException(
            "SEMI_MASKER #" + masker.id() + " is not part of any pipeline");
      }
      for (int target : masker.targetIds()) {
        Draft consumer = owner[target];
        if (consumer == null) {
          throw new PlannerInvariantException(
              "SEMI_MASKER #" + masker.id() + " targets operator #" + target + " outside the plan");
        }
        if (consumer == producer) {
          throw new PlannerInvariantException(
              "SEMI_MASKER #"
                  + masker.id()
                  + " and its target #"
                  + target
                  + " share a pipeline, so the mask cannot be complete first");
        }
        if (!consumer.maskProducers.contains(producer)) {
          consumer.maskProducers.add(producer);
        }
      }
    }
    List<Pipeline> pipelines = new ArrayList<>();
    order(root, pipelines);
    return pipelines;
  }

  private Draft draft(PhysicalOperator sink, Draft[] owner) {
    Draft existing = drafts.get(sink.id());
    if (existing != null) {
      return existing;
    }
    if (sink instanceof IterativeSink) {
      Draft draft = new Draft(sink, List.of(sink));
      claim(draft, List.of(sink), owner);
      PhysicalOperator child = iterativeDependencies.get(sink);
      if (child != null) {
        draft.dependencies.add(draft(child, owner));
      }
      return draft;
    }
    if (sink.children().isEmpty()) {
      throw new PlannerInvariantException(
          "operator #" + sink.id() + " of type " + sink.type() + " has no pipeline input");
    }
    List<PhysicalOperator> chain = new ArrayList<>();
    chain.add(sink);
    PhysicalOperator operator = sink.children().getFirst();
    while (true) {
      chain.add(operator);
      if (operator.isSource()) {
        break;
      }
      if (operator.children().isEmpty()) {
        throw new PlannerInvariantException(
            "operator #"
                + operator.id()
                + " of type "
                + operator.type()
                + " has no pipeline input");
      }
      operator = operator.children().getFirst();
    }
    Draft draft = new Draft(sink, chain.reversed());
    claim(draft, chain, owner);
    // Native schedules the right-most child first: a probe's build before its probe chain.
    for (PhysicalOperator member : chain) {
      List<PhysicalOperator> children = member.children();
      int first = member.isSource() ? 0 : 1;
      for (int i = children.size() - 1; i >= first; i--) {
        draft.dependencies.add(draft(children.get(i), owner));
      }
    }
    return draft;
  }

  /**
   * Binds a chain to its draft. An operator already owned by another draft would mean a shared
   * pipeline, which the mapper does not construct; it is reported as an invariant violation.
   */
  private void claim(Draft draft, List<PhysicalOperator> chain, Draft[] owner) {
    for (PhysicalOperator member : chain) {
      Draft current = owner[member.id()];
      if (current != null && current != draft) {
        throw new PlannerInvariantException(
            "operator #" + member.id() + " belongs to two pipelines");
      }
      owner[member.id()] = draft;
    }
    drafts.put(draft.sink.id(), draft);
  }

  private void order(Draft draft, List<Pipeline> pipelines) {
    if (draft.pipeline != null) {
      return;
    }
    if (draft.visiting) {
      throw new PlannerInvariantException(
          "SEMI_MASKER dependencies form a cycle through the pipeline of #" + draft.sink.id());
    }
    draft.visiting = true;
    for (Draft producer : draft.maskProducers) {
      order(producer, pipelines);
    }
    List<Pipeline> dependencies = new ArrayList<>();
    for (Draft dependency : draft.dependencies) {
      order(dependency, pipelines);
      if (!dependencies.contains(dependency.pipeline)) {
        dependencies.add(dependency.pipeline);
      }
    }
    for (Draft producer : draft.maskProducers) {
      if (!dependencies.contains(producer.pipeline)) {
        dependencies.add(producer.pipeline);
      }
    }
    draft.visiting = false;
    draft.pipeline =
        new Pipeline(
            pipelines.size(),
            draft.chain,
            dependencies,
            sinkLayouts.get(draft.sink).descriptor(),
            expressionStages(draft.chain));
    pipelines.add(draft.pipeline);
  }

  /**
   * Maximal runs of adjacent filters and projections, from the source towards the sink, each with
   * its ordered steps. A node label filter has native type {@code FILTER} but tests table IDs, not
   * an expression, so it ends a region; explain marks it {@code nodeLabels}. Filters and
   * projections never change flatness, so the flat chunks of a region are those at its first
   * operator's input plus the operator-owned chunks its projections write.
   */
  private List<ExpressionStageRegion> expressionStages(List<PhysicalOperator> chain) {
    List<ExpressionStageRegion> regions = new ArrayList<>();
    RegionDraft draft = null;
    for (PhysicalOperator operator : chain) {
      boolean expression = operator instanceof Filter || operator instanceof Projection;
      if (!expression) {
        if (draft != null) {
          regions.add(draft.build());
          draft = null;
        }
        continue;
      }
      if (draft == null) {
        draft = new RegionDraft(inputFlatChunks.get(operator));
      }
      draft.add(operator);
    }
    if (draft != null) {
      regions.add(draft.build());
    }
    return regions;
  }

  /** The region under construction by {@link #expressionStages}. */
  private static final class RegionDraft {
    private final List<Integer> ids = new ArrayList<>();
    private final List<DataPos> inputs = new ArrayList<>();
    private final List<DataPos> outputs = new ArrayList<>();
    private final List<ExpressionStageRegion.Step> steps = new ArrayList<>();
    private final Set<Integer> flatChunks;

    RegionDraft(Set<Integer> inputFlatChunks) {
      this.flatChunks = new TreeSet<>(inputFlatChunks);
    }

    void add(PhysicalOperator operator) {
      ids.add(operator.id());
      if (operator instanceof Filter filter) {
        collectReferences(filter.predicate(), inputs, outputs);
        steps.add(
            new ExpressionStageRegion.FilterStep(
                filter.id(),
                filter.predicate(),
                rowDomain(filter.predicate()),
                boxed(filter.outputScope())));
        return;
      }
      Projection projection = (Projection) operator;
      for (ExpressionStageRegion.Computed computed : projection.computed()) {
        collectReferences(computed.description(), inputs, outputs);
      }
      for (ExpressionStageRegion.Computed computed : projection.computed()) {
        if (!outputs.contains(computed.target())) {
          outputs.add(computed.target());
        }
        if (computed.flat()) {
          flatChunks.add(computed.target().chunkPosition());
        }
      }
      steps.add(
          new ExpressionStageRegion.ProjectionStep(
              projection.id(),
              projection.computed(),
              boxed(projection.discardedGroups()),
              boxed(projection.outputScope())));
    }

    /**
     * The chunk of the first unflat reference in argument order, as the scalar filter finds the
     * chunk owning its result's row domain, or {@code -1} for a flat predicate.
     */
    private int rowDomain(ExpressionDescription description) {
      return switch (description) {
        case ExpressionDescription.Reference reference ->
            flatChunks.contains(reference.position().chunkPosition())
                ? -1
                : reference.position().chunkPosition();
        case ExpressionDescription.Function function -> {
          for (ExpressionDescription child : function.children()) {
            int domain = rowDomain(child);
            if (domain >= 0) {
              yield domain;
            }
          }
          yield -1;
        }
        // A lambda body runs in the list's element domain; its row domain is the list's, or a
        // captured parent input's for a flat list.
        case ExpressionDescription.ListLambda lambda -> {
          int domain = rowDomain(lambda.list());
          yield domain >= 0 ? domain : rowDomain(lambda.body());
        }
        case ExpressionDescription.Case caseExpression -> {
          for (ExpressionDescription child : caseExpression.children()) {
            int domain = rowDomain(child);
            if (domain >= 0) {
              yield domain;
            }
          }
          yield -1;
        }
        case ExpressionDescription.Literal _,
            ExpressionDescription.Parameter _,
            ExpressionDescription.LambdaVariable _ ->
            -1;
      };
    }

    ExpressionStageRegion build() {
      return new ExpressionStageRegion(ids, inputs, outputs, steps, flatChunks);
    }

    private static List<Integer> boxed(int[] values) {
      List<Integer> list = new ArrayList<>(values.length);
      for (int value : values) {
        list.add(value);
      }
      return list;
    }
  }

  private static void collectReferences(
      ExpressionDescription description, List<DataPos> inputs, List<DataPos> outputs) {
    switch (description) {
      case ExpressionDescription.Reference reference -> {
        if (!outputs.contains(reference.position()) && !inputs.contains(reference.position())) {
          inputs.add(reference.position());
        }
      }
      case ExpressionDescription.Function function -> {
        for (ExpressionDescription child : function.children()) {
          collectReferences(child, inputs, outputs);
        }
      }
      case ExpressionDescription.ListLambda lambda -> {
        collectReferences(lambda.list(), inputs, outputs);
        collectReferences(lambda.body(), inputs, outputs);
      }
      case ExpressionDescription.Case caseExpression -> {
        for (ExpressionDescription child : caseExpression.children()) {
          collectReferences(child, inputs, outputs);
        }
      }
      case ExpressionDescription.Literal _,
          ExpressionDescription.Parameter _,
          ExpressionDescription.LambdaVariable _ -> {}
    }
  }
}
