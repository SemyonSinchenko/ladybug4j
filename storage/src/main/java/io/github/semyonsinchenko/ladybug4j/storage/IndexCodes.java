package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;

/**
 * Lookups over the contract index tables: native codes and type names resolve to their rows, and an
 * unknown code is a format error. Cold path: called per index declaration.
 *
 * <p>Lifetime: stateless.
 */
public final class IndexCodes {

  private IndexCodes() {}

  /** Resolves a native {@code IndexConstraintType} code, rejecting unknown values. */
  public static IndexConstraintType constraintType(int code) {
    for (IndexConstraintType type : IndexConstraintType.values()) {
      if (type.nativeCode() == code) {
        return type;
      }
    }
    throw new FormatException("unknown index constraint type code " + code);
  }

  /** Resolves a native {@code IndexDefinitionType} code, rejecting unknown values. */
  public static IndexDefinitionType definitionType(int code) {
    for (IndexDefinitionType type : IndexDefinitionType.values()) {
      if (type.nativeCode() == code) {
        return type;
      }
    }
    throw new FormatException("unknown index definition type code " + code);
  }

  /** The builtin index type named {@code typeName}, or {@code null} for any other name. */
  public static IndexType indexType(String typeName) {
    for (IndexType type : IndexType.values()) {
      if (type.typeName().equals(typeName)) {
        return type;
      }
    }
    return null;
  }
}
