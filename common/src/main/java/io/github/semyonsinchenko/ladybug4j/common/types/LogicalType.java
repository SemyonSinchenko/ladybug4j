package io.github.semyonsinchenko.ladybug4j.common.types;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.Objects;

/**
 * A native logical type without extra type information: the identity of {@link LogicalTypeId} and
 * its derived {@link PhysicalTypeId}. Which identities Ladybug4j types expressions with is the
 * support class of the contract table ({@link Types.TypeSupport#QUERY}); other identities appear
 * only as declared types or in diagnostics. {@code DATE} is {@code INT32} days since 1970-01-01.
 * {@code NODE} and {@code REL} identify pattern expressions without their native struct fields (a
 * bound pattern exposes its properties directly); other nested types and {@code DECIMAL} need extra
 * type information and are not representable.
 *
 * <p>Nullability is not part of a native type; bound expressions carry it separately.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record LogicalType(LogicalTypeId id) {

  public static final LogicalType ANY = new LogicalType(LogicalTypeId.ANY);
  public static final LogicalType BOOL = new LogicalType(LogicalTypeId.BOOL);
  public static final LogicalType INT64 = new LogicalType(LogicalTypeId.INT64);
  public static final LogicalType DATE = new LogicalType(LogicalTypeId.DATE);
  public static final LogicalType TIMESTAMP = new LogicalType(LogicalTypeId.TIMESTAMP);
  public static final LogicalType STRING = new LogicalType(LogicalTypeId.STRING);
  public static final LogicalType INTERNAL_ID = new LogicalType(LogicalTypeId.INTERNAL_ID);
  public static final LogicalType NODE = new LogicalType(LogicalTypeId.NODE);
  public static final LogicalType REL = new LogicalType(LogicalTypeId.REL);

  public LogicalType {
    Objects.requireNonNull(id, "id");
    boolean pattern = id == LogicalTypeId.NODE || id == LogicalTypeId.REL;
    if (id == LogicalTypeId.DECIMAL || (LogicalTypeUtils.isNested(id) && !pattern)) {
      throw new IllegalArgumentException(id + " needs extra type information");
    }
  }

  /** The derived native physical type. */
  public PhysicalTypeId physicalType() {
    return id.physicalType();
  }

  /**
   * Maps one serialized catalog or WAL type identity. Unknown codes are malformed input; nested,
   * decimal, and user-defined identities, and physical codes that disagree with the logical code,
   * are well-formed types this vocabulary cannot represent.
   */
  public static LogicalType fromSerialized(SerializedLogicalType serialized) {
    LogicalTypeId id = LogicalTypeUtils.logicalByCode(serialized.logicalCode());
    if (serialized.categoryCode() != SerializedLogicalType.CATEGORY_INTERNAL) {
      throw new UnsupportedFormatException("user-defined type " + serialized + " has no mapping");
    }
    if (id == LogicalTypeId.DECIMAL || LogicalTypeUtils.isNested(id)) {
      throw new UnsupportedFormatException(id + " needs extra type information");
    }
    if (id.physicalType().nativeCode() != serialized.physicalCode()) {
      throw new FormatException(
          "physical type code " + serialized.physicalCode() + " does not match " + id);
    }
    return new LogicalType(id);
  }

  /** Native {@code LogicalType::toString} of a type without extra information. */
  @Override
  public String toString() {
    return id.name();
  }
}
