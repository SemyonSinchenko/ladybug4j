package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.List;

/**
 * Native {@code StructTypeInfo::getStructFieldIdx} at {@code v0.22.1}: the field of a {@code
 * STRUCT} or {@code UNION} named by a key, matched after upper-casing both names with the simple
 * per-code-point mapping of native's utf8proc {@code StringUtils::toUpper}, the first declared
 * field winning when upper-cased names collide. A union's leading {@code tag} field is field 0, so
 * a member's field index is its member index plus one. The binder resolves {@code
 * STRUCT_EXTRACT}/{@code UNION_EXTRACT} keys through it, and execution resolves the same bound
 * literal key once per evaluator, so the rule exists once.
 *
 * <p>Lifetime: stateless utility.
 */
public final class NestedFields {

  /** The field index native returns for a missing name. */
  public static final int NOT_FOUND = -1;

  private NestedFields() {}

  /** The native field index of {@code key} in {@code type}, or {@link #NOT_FOUND}. */
  public static int fieldIndex(LogicalType type, String key) {
    List<LogicalType.StructField> fields = CastRules.fields(type);
    String wanted = upper(key);
    for (int i = 0; i < fields.size(); i++) {
      if (upper(fields.get(i).name()).equals(wanted)) {
        return i;
      }
    }
    return NOT_FOUND;
  }

  /**
   * The execution child index of native field {@code fieldIndex}: the field itself for a struct,
   * the member index for a union's member field, and {@code -1} for a union's tag.
   */
  public static int childIndex(LogicalType type, int fieldIndex) {
    return type.id() == LogicalTypeId.UNION ? fieldIndex - 1 : fieldIndex;
  }

  /** Native {@code StringUtils::toUpper}: utf8proc's simple upper case of each code point. */
  private static String upper(String name) {
    StringBuilder out = new StringBuilder(name.length());
    name.codePoints().forEach(codePoint -> out.appendCodePoint(Character.toUpperCase(codePoint)));
    return out.toString();
  }
}
