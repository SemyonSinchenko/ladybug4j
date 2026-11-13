package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import java.util.List;

/**
 * The single renderer of one kernel operation. It turns a {@link KernelDescriptor} and the caller's
 * value and validity expressions into Java code, either as a call to the definition ({@link
 * Form#CALL}) or as the definition's body inlined in a nested block ({@link Form#INLINE}).
 *
 * <p>The null rule is applied here identically for both outputs: a propagating rule skips the
 * definition when an input is null, the three-valued {@code AND} and {@code OR} rules derive
 * validity from both values and validities, and the null-sensitive rule passes the inputs' validity
 * to the definition and always reports a valid result, and the never-null rule passes the arguments
 * unchanged to a definition that reads its inputs' nulls itself. A fallible definition records its
 * failure in the error sink; the emitter checks the sink after the definition and hands the
 * rendered failure-method call to the caller's handler, so the error object exists only on the
 * failure path.
 *
 * <p>A descriptor with an {@code INT128} or {@code UINT128} output names a {@code Low} and a {@code
 * High} definition (change 123): the operation assigns the caller-declared locals {@code
 * <result>Low} and {@code <result>High}, the low word first, and the high word's definition owns
 * the error sink and the failure method. Only the propagating null rule has 128-bit outputs.
 *
 * <p>Every local the emitter declares contains {@code $}, which definitions may not use, so an
 * inlined body never collides with the renderer's names. The emitter renders no literal value and
 * no operation-specific expression: the definition text comes from {@link KernelBodies}.
 *
 * <p>Lifetime: stateless.
 */
public final class KernelEmitter {

  /** The emitter ABI version; part of every fused stage's cache key. */
  public static final int VERSION = 2;

  /** How the definition is rendered. */
  public enum Form {
    /** {@code Owner.method(args)}, as the build-time interpreter kernels use. */
    CALL,
    /** The extracted body in a nested block, as fused stages use. */
    INLINE
  }

  /** Renders the statement run when the error sink reports a failure. */
  @FunctionalInterface
  public interface FailureHandler {
    /**
     * @param failureCall the rendered {@code Owner.methodFailure(valueArgs)} call
     * @return the code to run inside the failure branch
     */
    String onFailure(String failureCall);
  }

  private KernelEmitter() {}

  /**
   * Renders one node.
   *
   * @param form call or inline
   * @param descriptor the node's kernel; it must name a definition
   * @param arguments the value arguments, one per definition parameter except the sink, in order
   * @param validities one validity expression per descriptor input
   * @param result the caller-declared result local the operation assigns, or for a 128-bit output
   *     the prefix of its {@code Low} and {@code High} locals
   * @param validity the caller-declared validity local the operation assigns
   * @param sink the caller's {@link ErrorSink} expression, used by fallible definitions
   * @param indent the indentation of every emitted line
   * @param onFailure renders the failure branch of a fallible definition
   * @throws IllegalStateException for a descriptor without a definition, an unsupported null rule,
   *     or a definition/argument mismatch
   */
  public static String render(
      Form form,
      KernelDescriptor descriptor,
      List<String> arguments,
      List<String> validities,
      String result,
      String validity,
      String sink,
      String indent,
      FailureHandler onFailure) {
    if (form == null || descriptor == null || onFailure == null) {
      throw new IllegalArgumentException("form, descriptor, and failure handler are required");
    }
    KernelMethod definition = descriptor.definition();
    if (definition.isNone()) {
      throw new IllegalStateException(
          "no definition for " + descriptor.implementation() + " " + descriptor.inputTypes());
    }
    boolean wide = descriptor.wideOutput();
    KernelBody body =
        KernelBodies.body(definition.owner(), definition.method() + (wide ? "High" : ""));
    KernelBody lowBody =
        wide ? KernelBodies.body(definition.owner(), definition.method() + "Low") : null;
    if (body == null || (wide && lowBody == null)) {
      throw new IllegalStateException(
          "no extracted body for " + definition.reference() + "; run generateKernelBodies");
    }
    int expectedArguments = body.parameterTypes().size() - (body.fallible() ? 1 : 0);
    if (wide && (lowBody.fallible() || lowBody.parameterTypes().size() != expectedArguments)) {
      throw new IllegalStateException(
          definition.reference() + "Low must take the high word's arguments without a sink");
    }
    if (wide && descriptor.nullRule() != NullRule.PROPAGATE) {
      throw new IllegalStateException(
          definition.reference() + ": a 128-bit output needs the propagating null rule");
    }
    if (arguments.size() != expectedArguments) {
      throw new IllegalStateException(
          definition.reference()
              + " takes "
              + expectedArguments
              + " arguments, got "
              + arguments.size());
    }
    if (validities.size() != descriptor.inputTypes().size()) {
      throw new IllegalStateException(
          descriptor.implementation()
              + " "
              + descriptor.inputTypes()
              + " has "
              + descriptor.inputTypes().size()
              + " inputs, got "
              + validities.size()
              + " validities");
    }
    StringBuilder out = new StringBuilder();
    switch (descriptor.nullRule()) {
      case PROPAGATE ->
          propagate(
              out,
              form,
              descriptor,
              body,
              lowBody,
              arguments,
              validities,
              result,
              validity,
              sink,
              indent,
              onFailure);
      case THREE_VALUED_AND ->
          threeValued(
              out, form, body, arguments, validities, result, validity, indent, sink, false);
      case THREE_VALUED_OR ->
          threeValued(out, form, body, arguments, validities, result, validity, indent, sink, true);
      case NEVER_NULL_INPUT_SENSITIVE ->
          inputSensitive(out, form, body, validities, result, validity, indent, sink);
      case NEVER_NULL -> {
        definition(out, form, body, arguments, result, indent, sink);
        out.append(indent).append(validity).append(" = true;\n");
      }
      case IGNORE_NULLS ->
          throw new IllegalStateException(
              descriptor.implementation() + " has no scalar null rule and cannot be rendered");
    }
    return out.toString();
  }

  private static void propagate(
      StringBuilder out,
      Form form,
      KernelDescriptor descriptor,
      KernelBody body,
      KernelBody lowBody,
      List<String> arguments,
      List<String> validities,
      String result,
      String validity,
      String sink,
      String indent,
      FailureHandler onFailure) {
    if (validities.stream().allMatch("true"::equals)) {
      // Every input is known valid, as in a dense loop that applies validity a word at a time:
      // the definition runs unconditionally, with no validity locals or branch.
      out.append(indent).append(validity).append(" = true;\n");
      if (lowBody != null) {
        arguments(
            out, form, body, arguments, result + "High", sink, indent, lowBody, result + "Low");
      } else {
        arguments(out, form, body, arguments, result, sink, indent, null, null);
      }
      if (descriptor.errorBehavior() != ErrorBehavior.NEVER) {
        failure(out, body, arguments.size(), sink, indent, onFailure);
      }
      return;
    }
    for (int i = 0; i < validities.size(); i++) {
      out.append(indent)
          .append("final boolean v$")
          .append(i)
          .append(" = ")
          .append(validities.get(i))
          .append(";\n");
    }
    out.append(indent).append(validity).append(" = ");
    for (int i = 0; i < validities.size(); i++) {
      out.append(i == 0 ? "" : " && ").append("v$").append(i);
    }
    out.append(";\n");
    out.append(indent).append("if (").append(validity).append(") {\n");
    if (lowBody != null) {
      arguments(
          out,
          form,
          body,
          arguments,
          result + "High",
          sink,
          indent + "  ",
          lowBody,
          result + "Low");
    } else {
      arguments(out, form, body, arguments, result, sink, indent + "  ", null, null);
    }
    if (descriptor.errorBehavior() != ErrorBehavior.NEVER) {
      failure(out, body, arguments.size(), sink, indent + "  ", onFailure);
    }
    out.append(indent).append("}\n");
  }

  /**
   * Kleene logic over two Boolean inputs whose values are read even when null: the result is valid
   * when both inputs are, or when one valid input dominates ({@code false} for {@code AND}, {@code
   * true} for {@code OR}). The definition's value is then correct whatever a null input holds.
   */
  private static void threeValued(
      StringBuilder out,
      Form form,
      KernelBody body,
      List<String> arguments,
      List<String> validities,
      String result,
      String validity,
      String indent,
      String sink,
      boolean disjunction) {
    for (int i = 0; i < arguments.size(); i++) {
      out.append(indent)
          .append("final boolean p$")
          .append(i)
          .append(" = ")
          .append(arguments.get(i))
          .append(";\n");
    }
    for (int i = 0; i < validities.size(); i++) {
      out.append(indent)
          .append("final boolean v$")
          .append(i)
          .append(" = ")
          .append(validities.get(i))
          .append(";\n");
    }
    definition(out, form, body, prefixed(arguments.size(), "p$"), result, indent, sink);
    String dominant = disjunction ? "" : "!";
    out.append(indent).append(validity).append(" = (v$0 && v$1)");
    out.append(" || (v$0 && ")
        .append(dominant)
        .append("p$0) || (v$1 && ")
        .append(dominant)
        .append("p$1);\n");
  }

  private static void inputSensitive(
      StringBuilder out,
      Form form,
      KernelBody body,
      List<String> validities,
      String result,
      String validity,
      String indent,
      String sink) {
    for (int i = 0; i < validities.size(); i++) {
      out.append(indent)
          .append("final boolean v$")
          .append(i)
          .append(" = ")
          .append(validities.get(i))
          .append(";\n");
    }
    definition(out, form, body, prefixed(validities.size(), "v$"), result, indent, sink);
    out.append(indent).append(validity).append(" = true;\n");
  }

  /**
   * Hoists the arguments into typed locals and assigns the definition's return to {@code result}.
   */
  private static void arguments(
      StringBuilder out,
      Form form,
      KernelBody body,
      List<String> arguments,
      String result,
      String sink,
      String indent,
      KernelBody lowBody,
      String lowResult) {
    for (int i = 0; i < arguments.size(); i++) {
      out.append(indent)
          .append("final ")
          .append(body.parameterTypes().get(i))
          .append(" a$")
          .append(i)
          .append(" = ")
          .append(arguments.get(i))
          .append(";\n");
    }
    if (lowBody != null) {
      // Both words are pure functions of the same arguments; the low word comes first.
      definition(out, form, lowBody, prefixed(arguments.size(), "a$"), lowResult, indent, sink);
    }
    definition(out, form, body, prefixed(arguments.size(), "a$"), result, indent, sink);
  }

  /** Renders the call or the inline block into {@code result}. */
  private static void definition(
      StringBuilder out,
      Form form,
      KernelBody body,
      List<String> argumentExprs,
      String result,
      String indent,
      String sink) {
    if (form == Form.CALL) {
      out.append(indent)
          .append(result)
          .append(" = ")
          .append(body.owner())
          .append('.')
          .append(body.method())
          .append('(')
          .append(String.join(", ", argumentExprs));
      if (body.fallible()) {
        out.append(", ").append(sink);
      }
      out.append(");\n");
      return;
    }
    out.append(indent).append("{\n");
    String inner = indent + "  ";
    for (int i = 0; i < body.parameterTypes().size(); i++) {
      String argument = i < argumentExprs.size() ? argumentExprs.get(i) : sink;
      out.append(inner)
          .append("final ")
          .append(body.parameterTypes().get(i))
          .append(' ')
          .append(body.parameterNames().get(i))
          .append(" = ")
          .append(argument)
          .append(";\n");
    }
    if (!body.statements().isEmpty()) {
      for (String line : body.statements().split("\n", -1)) {
        out.append(inner).append(line).append('\n');
      }
    }
    out.append(inner).append(result).append(" = (").append(body.resultExpression()).append(");\n");
    out.append(indent).append("}\n");
  }

  private static void failure(
      StringBuilder out,
      KernelBody body,
      int valueArguments,
      String sink,
      String indent,
      FailureHandler onFailure) {
    String call =
        body.owner()
            + "."
            + body.method()
            + "Failure("
            + String.join(", ", prefixed(valueArguments, "a$"))
            + ")";
    String branch = onFailure.onFailure(call);
    if (branch == null) {
      throw new IllegalStateException("a fallible definition needs a failure handler");
    }
    out.append(indent).append("if (").append(sink).append(".takeFailure()) {\n");
    for (String line : branch.split("\n", -1)) {
      out.append(indent).append("  ").append(line).append('\n');
    }
    out.append(indent).append("}\n");
  }

  private static List<String> prefixed(int count, String prefix) {
    java.util.ArrayList<String> names = new java.util.ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      names.add(prefix + i);
    }
    return names;
  }
}
