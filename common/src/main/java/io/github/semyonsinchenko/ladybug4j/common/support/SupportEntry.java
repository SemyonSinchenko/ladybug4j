package io.github.semyonsinchenko.ladybug4j.common.support;

import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One public contract's support and ownership metadata: the owning module ({@code area}), the
 * contract name, the {@link SupportStatus}, a globally unique stable diagnostic identifier, the
 * {@link StateOwnership} classifications the contract participates in, and the supported scope.
 *
 * <p>The supported scope is an explicit human-readable claim about the supported native versions
 * and/or types, or a statement that the contract is JVM-specific. Placeholder entries carry an
 * empty scope: they claim nothing. Diagnostic identifiers are stable names, never derived from enum
 * ordinals or list positions.
 *
 * <p>Lifetime: an entry is immutable support metadata ({@code IMMUTABLE_PLAN}).
 */
public record SupportEntry(
    String area,
    String contract,
    SupportStatus status,
    String diagnosticId,
    Set<StateOwnership> ownership,
    String supportedScope) {

  private static final Pattern AREA = Pattern.compile("[a-z][a-z0-9]*");
  private static final Pattern CONTRACT = Pattern.compile("[A-Z][A-Za-z0-9]*");
  private static final Pattern DIAGNOSTIC_ID = Pattern.compile("LBJ-[a-z0-9]+(-[a-z0-9]+)*");

  public SupportEntry {
    if (!AREA.matcher(area).matches()) {
      throw new IllegalArgumentException("area must be a lowercase module name: " + area);
    }
    if (!CONTRACT.matcher(contract).matches()) {
      throw new IllegalArgumentException("contract must be a simple class name: " + contract);
    }
    if (!DIAGNOSTIC_ID.matcher(diagnosticId).matches()) {
      throw new IllegalArgumentException(
          "diagnosticId must look like LBJ-area-contract-name: " + diagnosticId);
    }
    ownership = Set.copyOf(ownership);
    supportedScope = supportedScope == null ? "" : supportedScope;
    switch (status) {
      case PLACEHOLDER -> {
        if (!supportedScope.isEmpty()) {
          throw new IllegalArgumentException("placeholder entries claim no scope: " + diagnosticId);
        }
      }
      case IMPLEMENTED, PARTIAL -> {
        if (supportedScope.isBlank()) {
          throw new IllegalArgumentException(
              "implemented and partial entries must state their supported scope: " + diagnosticId);
        }
      }
    }
  }

  /** A {@link SupportStatus#PLACEHOLDER} entry claiming no scope and no behavior. */
  public static SupportEntry placeholder(String area, String contract, String diagnosticId) {
    return placeholder(area, contract, diagnosticId, Set.of());
  }

  /**
   * A {@link SupportStatus#PLACEHOLDER} entry recording the ownership classifications the contract
   * participates in once implemented. It claims no scope and no behavior.
   */
  public static SupportEntry placeholder(
      String area, String contract, String diagnosticId, Set<StateOwnership> ownership) {
    return new SupportEntry(area, contract, SupportStatus.PLACEHOLDER, diagnosticId, ownership, "");
  }

  /** An {@link SupportStatus#IMPLEMENTED} entry claiming the given scope. */
  public static SupportEntry implemented(
      String area,
      String contract,
      String diagnosticId,
      Set<StateOwnership> ownership,
      String supportedScope) {
    return new SupportEntry(
        area, contract, SupportStatus.IMPLEMENTED, diagnosticId, ownership, supportedScope);
  }

  /** A {@link SupportStatus#PARTIAL} entry whose scope names its supported subset. */
  public static SupportEntry partial(
      String area,
      String contract,
      String diagnosticId,
      Set<StateOwnership> ownership,
      String supportedScope) {
    return new SupportEntry(
        area, contract, SupportStatus.PARTIAL, diagnosticId, ownership, supportedScope);
  }
}
