package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Ports {@code BuiltInFunctionsUtils} overload matching and its mismatch message of v0.22.1. */
public final class FunctionMatcher {

  private FunctionMatcher() {}

  public static FunctionOverload matchScalar(
      FunctionDescriptor function, List<LogicalTypeId> inputs) {
    List<FunctionOverload> candidates = new ArrayList<>();
    long minCost = Long.MAX_VALUE;
    for (FunctionOverload overload : function.overloads()) {
      long cost =
          overload.scalarImplementation().isVarLength()
              ? varLengthCost(inputs, overload.parameterTypes().get(0))
              : parameterCost(inputs, overload.parameterTypes());
      if (cost < 0) {
        continue;
      }
      if (cost < minCost) {
        candidates.clear();
        candidates.add(overload);
        minCost = cost;
      } else if (cost == minCost) {
        candidates.add(overload);
      }
    }
    if (candidates.isEmpty()) {
      StringBuilder supported = new StringBuilder();
      for (FunctionOverload overload : function.overloads()) {
        if (!overload.parameterTypes().isEmpty()) {
          supported.append(overload.signature()).append('\n');
        }
      }
      throw new FunctionMismatchException(
          mismatchMessage(function.name(), inputs, supported.toString(), false));
    }
    if (candidates.size() > 1) {
      return bestMatch(candidates);
    }
    validateSpecialCases(function, inputs, candidates.get(0));
    return candidates.get(0);
  }

  /**
   * Native {@code validateSpecialCases}: {@code +} must not resolve to string concatenation unless
   * both inputs are strings, as when {@code (BOOL, INT64)} casts to {@code (STRING, STRING)} only.
   */
  private static void validateSpecialCases(
      FunctionDescriptor function, List<LogicalTypeId> inputs, FunctionOverload candidate) {
    if (!function.name().equals("+")) {
      return;
    }
    List<LogicalTypeId> targets = candidate.parameterTypes();
    if ((inputs.get(0) != LogicalTypeId.STRING || inputs.get(1) != LogicalTypeId.STRING)
        && targets.get(0) == LogicalTypeId.STRING
        && targets.get(1) == LogicalTypeId.STRING) {
      StringBuilder message =
          new StringBuilder("Cannot match a built-in function for given function ")
              .append(function.name())
              .append(FunctionOverload.typeList(inputs))
              .append(". Supported inputs are\n");
      for (FunctionOverload overload : function.overloads()) {
        message.append(overload.signature()).append('\n');
      }
      throw new FunctionMismatchException(message.toString());
    }
  }

  public static FunctionOverload matchAggregate(
      FunctionDescriptor function, List<LogicalTypeId> inputs, boolean distinct) {
    for (FunctionOverload overload : function.overloads()) {
      if (aggregateMatches(inputs, distinct, overload, false)) {
        return overload;
      }
    }
    if (inputs.contains(LogicalTypeId.ANY)) {
      // Native defers unresolved ANY inputs (parameters, untyped NULL) to the first overload
      // whose concrete parameter types they could take.
      for (FunctionOverload overload : function.overloads()) {
        if (aggregateMatches(inputs, distinct, overload, true)) {
          return overload;
        }
      }
    }
    StringBuilder supported = new StringBuilder();
    for (FunctionOverload overload : function.overloads()) {
      supported.append(overload.distinct() ? "DISTINCT " : "").append(overload.signature());
      supported.append('\n');
    }
    throw new FunctionMismatchException(
        mismatchMessage(function.name(), inputs, supported.toString(), distinct));
  }

  private static boolean aggregateMatches(
      List<LogicalTypeId> inputs, boolean distinct, FunctionOverload overload, boolean anyInput) {
    List<LogicalTypeId> parameters = overload.parameterTypes();
    if (inputs.size() != parameters.size() || distinct != overload.distinct()) {
      return false;
    }
    for (int i = 0; i < inputs.size(); i++) {
      LogicalTypeId parameter = parameters.get(i);
      boolean wildcard =
          parameter == LogicalTypeId.ANY || (anyInput && inputs.get(i) == LogicalTypeId.ANY);
      if (!wildcard && inputs.get(i) != parameter) {
        return false;
      }
    }
    return true;
  }

  /**
   * Native {@code matchFunction} for a rewrite function set: the same cost matching and {@code
   * getBestMatch} tie-break as scalar functions, over bare parameter lists because a native {@code
   * RewriteFunction} has no return type. The mismatch lines are {@code signatureToString()} without
   * the scalar {@code -> RETURN} suffix.
   */
  static List<LogicalTypeId> matchRewrite(
      String name, List<List<LogicalTypeId>> overloads, List<LogicalTypeId> inputs) {
    List<List<LogicalTypeId>> candidates = new ArrayList<>();
    long minCost = Long.MAX_VALUE;
    for (List<LogicalTypeId> parameters : overloads) {
      long cost = parameterCost(inputs, parameters);
      if (cost < 0) {
        continue;
      }
      if (cost < minCost) {
        candidates.clear();
        candidates.add(parameters);
        minCost = cost;
      } else if (cost == minCost) {
        candidates.add(parameters);
      }
    }
    if (candidates.isEmpty()) {
      StringBuilder supported = new StringBuilder();
      for (List<LogicalTypeId> parameters : overloads) {
        if (!parameters.isEmpty()) {
          supported.append(FunctionOverload.typeList(parameters)).append('\n');
        }
      }
      throw new FunctionMismatchException(
          mismatchMessage(name, inputs, supported.toString(), false));
    }
    if (candidates.size() == 1) {
      return candidates.get(0);
    }
    List<LogicalTypeId> result = candidates.get(0);
    int bestCost = bestMatchCost(result);
    for (int i = 1; i < candidates.size(); i++) {
      int cost = bestMatchCost(candidates.get(i));
      if (cost < bestCost) {
        bestCost = cost;
        result = candidates.get(i);
      }
    }
    return result;
  }

  /** Summed cast cost, or -1 when the arity differs or one argument has no implicit cast. */
  private static long parameterCost(List<LogicalTypeId> inputs, List<LogicalTypeId> parameters) {
    if (inputs.size() != parameters.size()) {
      return -1;
    }
    long cost = 0;
    for (int i = 0; i < inputs.size(); i++) {
      int castCost = CastRules.castCost(inputs.get(i), parameters.get(i));
      if (castCost == CastRules.UNDEFINED) {
        return -1;
      }
      cost += castCost;
    }
    return cost;
  }

  /**
   * Native {@code matchVarLengthParameters}: every argument, of any count, casts to the one
   * parameter type.
   */
  private static long varLengthCost(List<LogicalTypeId> inputs, LogicalTypeId parameter) {
    long cost = 0;
    for (LogicalTypeId input : inputs) {
      int castCost = CastRules.castCost(input, parameter);
      if (castCost == CastRules.UNDEFINED) {
        return -1;
      }
      cost += castCost;
    }
    return cost;
  }

  /** Native {@code getBestMatch}: prefer fewer non-STRING and fewer distinct parameter types. */
  private static FunctionOverload bestMatch(List<FunctionOverload> candidates) {
    FunctionOverload result = null;
    int bestCost = Integer.MAX_VALUE;
    for (FunctionOverload candidate : candidates) {
      int cost = bestMatchCost(candidate.parameterTypes());
      if (cost < bestCost) {
        bestCost = cost;
        result = candidate;
      }
    }
    return result;
  }

  /** The {@code getBestMatch} cost of one candidate's parameter list. */
  private static int bestMatchCost(List<LogicalTypeId> parameters) {
    int cost = 0;
    Set<LogicalTypeId> distinctTypes = new HashSet<>();
    for (LogicalTypeId parameter : parameters) {
      if (parameter != LogicalTypeId.STRING) {
        cost++;
      }
      if (distinctTypes.add(parameter)) {
        cost++;
      }
    }
    return cost;
  }

  /**
   * Native {@code getFunctionMatchFailureMsg} with its {@code alignedString} continuation lines.
   */
  static String mismatchMessage(
      String name, List<LogicalTypeId> inputs, String supportedInputs, boolean distinct) {
    StringBuilder out = new StringBuilder();
    out.append("Function ").append(name).append(" did not receive correct arguments:\n");
    out.append("Actual:   ").append(distinct ? "DISTINCT " : "");
    out.append(inputs.isEmpty() ? "()" : FunctionOverload.typeList(inputs)).append('\n');
    out.append("Expected: ");
    if (supportedInputs.isEmpty()) {
      out.append("()");
    } else {
      String padding = " ".repeat("Expected: ".length());
      String[] lines = supportedInputs.split("\n");
      for (int i = 0; i < lines.length; i++) {
        out.append(i == 0 ? "" : padding).append(lines[i]).append('\n');
      }
    }
    return out.append('\n').toString();
  }
}
