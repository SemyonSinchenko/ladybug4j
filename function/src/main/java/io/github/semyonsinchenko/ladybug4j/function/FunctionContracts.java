package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code function} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class FunctionContracts {

  /** Explicit function-kind vocabulary with stable codes. */
  public static final SupportEntry FUNCTION_KIND =
      implemented(
          "function",
          "FunctionKind",
          "LBJ-function-kind",
          Set.of(),
          "explicit stable codes 10-30; native numeric encodings are fixture-established "
              + "in later stages");

  /** Function descriptor root contract. */
  public static final SupportEntry FUNCTION_DESCRIPTOR =
      placeholder(
          "function",
          "FunctionDescriptor",
          "LBJ-function-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Loadable extension functions placeholder. */
  public static final SupportEntry EXTENSION_FUNCTIONS =
      placeholder("function", "ExtensionFunctions", "LBJ-function-extension-functions");

  /** Arbitrary user-defined functions placeholder. */
  public static final SupportEntry ARBITRARY_USER_FUNCTIONS =
      placeholder("function", "ArbitraryUserFunctions", "LBJ-function-arbitrary-user-functions");

  private FunctionContracts() {}

  /** Every {@code function} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        FUNCTION_KIND, FUNCTION_DESCRIPTOR, EXTENSION_FUNCTIONS, ARBITRARY_USER_FUNCTIONS);
  }
}
