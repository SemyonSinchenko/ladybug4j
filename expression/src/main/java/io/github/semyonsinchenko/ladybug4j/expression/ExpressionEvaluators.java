package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a worker's evaluator tree from a shared {@link ExpressionDescription}: native {@code
 * ExpressionMapper::getEvaluator} followed by {@code init}. Children are created before their
 * parent, so a function sees its children's result states when it resolves its own.
 */
public final class ExpressionEvaluators {

  private ExpressionEvaluators() {}

  /**
   * Creates the evaluator of {@code description} over {@code inputChunks}, the caller's ordered
   * chunks that every {@link ExpressionDescription.Reference} position indexes. Owned result
   * buffers are allocated under {@code governor} and registered with {@code scope}. Any failure
   * closes every evaluator created so far.
   *
   * @throws IllegalStateException for unflat inputs of two factorization domains, a planner
   *     invariant violation
   * @throws IllegalArgumentException for a reference to a missing input
   */
  public static ExpressionEvaluator create(
      ExpressionDescription description,
      List<DataChunk> inputChunks,
      MemoryGovernor governor,
      MemoryScope scope) {
    return create(description, inputChunks, ExecutionParameters.NONE, governor, scope);
  }

  /**
   * {@link #create(ExpressionDescription, List, MemoryGovernor, MemoryScope)} for one execution
   * whose query parameters are {@code parameters}: every {@link ExpressionDescription.Parameter}
   * becomes a literal evaluator over its value.
   *
   * @throws IllegalStateException for a parameter {@code parameters} has no value of its type for
   */
  public static ExpressionEvaluator create(
      ExpressionDescription description,
      List<DataChunk> inputChunks,
      ExecutionParameters parameters,
      MemoryGovernor governor,
      MemoryScope scope) {
    return build(description, inputChunks, Map.of(), parameters, governor, scope);
  }

  private static ExpressionEvaluator build(
      ExpressionDescription description,
      List<DataChunk> inputChunks,
      Map<String, ValueVector> variables,
      ExecutionParameters parameters,
      MemoryGovernor governor,
      MemoryScope scope) {
    return switch (description) {
      case ExpressionDescription.Literal literal ->
          LiteralExpressionEvaluator.create(literal, governor, scope);
      case ExpressionDescription.Parameter parameter ->
          LiteralExpressionEvaluator.create(parameter.resolve(parameters), governor, scope);
      case ExpressionDescription.Reference reference ->
          ReferenceExpressionEvaluator.create(reference, inputChunks);
      case ExpressionDescription.LambdaVariable variable -> {
        ValueVector elements = variables.get(variable.variable());
        if (elements == null) {
          throw new IllegalArgumentException(
              variable.source().renderedText() + " reads a variable outside its lambda");
        }
        yield new LambdaParamEvaluator(variable, elements);
      }
      case ExpressionDescription.ListLambda lambda ->
          listLambda(lambda, inputChunks, variables, parameters, governor, scope);
      case ExpressionDescription.Function function -> {
        List<ExpressionEvaluator> children = new ArrayList<>(function.children().size());
        try {
          for (ExpressionDescription child : function.children()) {
            children.add(build(child, inputChunks, variables, parameters, governor, scope));
          }
          yield switch (function.family()) {
            case NODE_REL ->
                PatternExpressionEvaluator.create(function, List.copyOf(children), governor, scope);
            case PATH ->
                PathExpressionEvaluator.create(function, List.copyOf(children), governor, scope);
            case FUNCTION ->
                ExpressionDescription.shortCircuits(function)
                    ? ShortCircuitEvaluator.create(
                        function, children.get(0), children.get(1), inputChunks, governor, scope)
                    : FunctionExpressionEvaluator.create(
                        function, List.copyOf(children), governor, scope);
            case LITERAL, REFERENCE, CASE_ELSE, LAMBDA_PARAM, LIST_LAMBDA ->
                throw new IllegalStateException(
                    "a function description has family " + function.family());
          };
        } catch (RuntimeException | Error failure) {
          for (int i = children.size() - 1; i >= 0; i--) {
            children.get(i).close();
          }
          throw failure;
        }
      }
      case ExpressionDescription.Case caseExpression ->
          caseEvaluator(caseExpression, inputChunks, variables, parameters, governor, scope);
    };
  }

  /** A CASE over its conditions, results and ELSE, built in that order. */
  private static ExpressionEvaluator caseEvaluator(
      ExpressionDescription.Case description,
      List<DataChunk> inputChunks,
      Map<String, ValueVector> variables,
      ExecutionParameters parameters,
      MemoryGovernor governor,
      MemoryScope scope) {
    List<ExpressionEvaluator> built = new ArrayList<>();
    try {
      List<ExpressionEvaluator> whens = new ArrayList<>(description.whens().size());
      List<ExpressionEvaluator> thens = new ArrayList<>(description.thens().size());
      for (int i = 0; i < description.whens().size(); i++) {
        ExpressionEvaluator when =
            build(description.whens().get(i), inputChunks, variables, parameters, governor, scope);
        built.add(when);
        whens.add(when);
        ExpressionEvaluator then =
            build(description.thens().get(i), inputChunks, variables, parameters, governor, scope);
        built.add(then);
        thens.add(then);
      }
      ExpressionEvaluator elseEvaluator =
          build(description.elseExpression(), inputChunks, variables, parameters, governor, scope);
      built.add(elseEvaluator);
      return CaseExpressionEvaluator.create(
          description, whens, thens, elseEvaluator, inputChunks, governor, scope);
    } catch (RuntimeException | Error failure) {
      for (int i = built.size() - 1; i >= 0; i--) {
        built.get(i).close();
      }
      throw failure;
    }
  }

  /**
   * A list lambda: the list in the caller's domain, then the element domain with one captured
   * vector per unflat input and per enclosing lambda variable the body reads, then the body over
   * the caller's chunks plus the element domain, with its own variables bound to the element
   * vector.
   */
  private static ExpressionEvaluator listLambda(
      ExpressionDescription.ListLambda lambda,
      List<DataChunk> inputChunks,
      Map<String, ValueVector> variables,
      ExecutionParameters parameters,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (lambda.overload().scalarImplementation() == ScalarImplementation.LIST_REDUCE) {
      return listReduce(lambda, inputChunks, variables, parameters, governor, scope);
    }
    ListLambdaEvaluator.Parts parts = new ListLambdaEvaluator.Parts();
    parts.description = lambda;
    try {
      parts.list = build(lambda.list(), inputChunks, variables, parameters, governor, scope);
      Captures captures = new Captures(inputChunks, variables, lambda.variables());
      ExpressionDescription body = captures.rewrite(lambda.body(), inputChunks.size());
      ListLambdaEvaluator.allocateDomain(parts, captures.layouts, governor, scope);
      parts.captureSources = captures.sources.toArray(new ValueVector[0]);
      parts.captureFlat = new boolean[parts.captureSources.length];
      List<DataChunk> bodyChunks = new ArrayList<>(inputChunks);
      bodyChunks.add(parts.domain);
      Map<String, ValueVector> bodyVariables = new HashMap<>(variables);
      for (String variable : lambda.variables()) {
        bodyVariables.put(variable, parts.parameter);
      }
      parts.body = build(body, bodyChunks, bodyVariables, parameters, governor, scope);
      return ListLambdaEvaluator.complete(parts, governor, scope);
    } catch (RuntimeException | Error failure) {
      parts.close();
      throw failure;
    }
  }

  /**
   * {@code LIST_REDUCE}: as {@link #listLambda}, with the lambda's first variable bound to the
   * accumulator vector and its second to the element vector.
   */
  private static ExpressionEvaluator listReduce(
      ExpressionDescription.ListLambda lambda,
      List<DataChunk> inputChunks,
      Map<String, ValueVector> variables,
      ExecutionParameters parameters,
      MemoryGovernor governor,
      MemoryScope scope) {
    ListReduceEvaluator.Parts parts = new ListReduceEvaluator.Parts();
    parts.description = lambda;
    try {
      parts.list = build(lambda.list(), inputChunks, variables, parameters, governor, scope);
      Captures captures = new Captures(inputChunks, variables, lambda.variables());
      ExpressionDescription body = captures.rewrite(lambda.body(), inputChunks.size());
      ListReduceEvaluator.allocateDomain(parts, captures.layouts, governor, scope);
      parts.captureSources = captures.sources.toArray(new ValueVector[0]);
      parts.captureFlat = new boolean[parts.captureSources.length];
      List<DataChunk> bodyChunks = new ArrayList<>(inputChunks);
      bodyChunks.add(parts.domain);
      Map<String, ValueVector> bodyVariables = new HashMap<>(variables);
      bodyVariables.put(lambda.variables().get(0), parts.accumulator);
      bodyVariables.put(lambda.variables().get(1), parts.element);
      parts.body = build(body, bodyChunks, bodyVariables, parameters, governor, scope);
      return ListReduceEvaluator.complete(parts, governor, scope);
    } catch (RuntimeException | Error failure) {
      parts.close();
      throw failure;
    }
  }

  /**
   * The values a lambda body reads from outside its element domain: every reference to an unflat
   * input chunk and every enclosing lambda's variable becomes a reference into the element domain
   * chunk, slot 1 onward, filled per child batch with each element's parent value. Flat inputs keep
   * their references. Nested lambdas are rewritten too, so their own captures come from this
   * element domain.
   */
  private static final class Captures {
    private final List<DataChunk> inputChunks;
    private final Map<String, ValueVector> variables;
    private final List<String> own;
    private final Map<Object, Integer> slots = new HashMap<>();
    final List<ValueVector> sources = new ArrayList<>();
    // Each capture copies its source's own layout: an optionally bound node's internal ID, for
    // one, has validity that the type's default layout lacks.
    final List<VectorLayout> layouts = new ArrayList<>();

    Captures(List<DataChunk> inputChunks, Map<String, ValueVector> variables, List<String> own) {
      this.inputChunks = inputChunks;
      this.variables = variables;
      this.own = own;
    }

    ExpressionDescription rewrite(ExpressionDescription description, int domainChunk) {
      return switch (description) {
        case ExpressionDescription.Literal literal -> literal;
        case ExpressionDescription.Parameter parameter -> parameter;
        case ExpressionDescription.Case caseExpression -> {
          List<ExpressionDescription> whens = new ArrayList<>();
          List<ExpressionDescription> thens = new ArrayList<>();
          for (int i = 0; i < caseExpression.whens().size(); i++) {
            whens.add(rewrite(caseExpression.whens().get(i), domainChunk));
            thens.add(rewrite(caseExpression.thens().get(i), domainChunk));
          }
          yield new ExpressionDescription.Case(
              whens,
              thens,
              rewrite(caseExpression.elseExpression(), domainChunk),
              caseExpression.logicalType(),
              caseExpression.source());
        }
        case ExpressionDescription.Reference reference -> {
          DataPos position = reference.position();
          DataChunk chunk =
              position.chunkPosition() < inputChunks.size()
                  ? inputChunks.get(position.chunkPosition())
                  : null;
          if (chunk == null
              || chunk.state().domainState() == DataChunkState.DomainState.FLAT
              || position.vectorPosition() >= chunk.vectorSlots()
              || chunk.vector(position.vectorPosition()) == null) {
            yield reference;
          }
          int slot = slot(position, chunk.vector(position.vectorPosition()));
          yield new ExpressionDescription.Reference(
              reference.logicalType(), new DataPos(domainChunk, slot), reference.source());
        }
        case ExpressionDescription.LambdaVariable variable -> {
          if (own.contains(variable.variable()) || !variables.containsKey(variable.variable())) {
            yield variable;
          }
          int slot = slot(variable.variable(), variables.get(variable.variable()));
          yield new ExpressionDescription.Reference(
              variable.logicalType(), new DataPos(domainChunk, slot), variable.source());
        }
        case ExpressionDescription.Function function -> {
          List<ExpressionDescription> children = new ArrayList<>();
          for (ExpressionDescription child : function.children()) {
            children.add(rewrite(child, domainChunk));
          }
          yield new ExpressionDescription.Function(
              function.overload(),
              function.kernel(),
              children,
              function.logicalType(),
              function.source());
        }
        case ExpressionDescription.ListLambda nested ->
            new ExpressionDescription.ListLambda(
                nested.overload(),
                nested.kernel(),
                rewrite(nested.list(), domainChunk),
                nested.variables(),
                rewrite(nested.body(), domainChunk),
                nested.logicalType(),
                nested.source());
      };
    }

    private int slot(Object key, ValueVector source) {
      Integer slot = slots.get(key);
      if (slot == null) {
        slot = sources.size() + 1;
        slots.put(key, slot);
        sources.add(source);
        layouts.add(source.layout());
      }
      return slot;
    }
  }
}
