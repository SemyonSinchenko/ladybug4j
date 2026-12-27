package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable, validated physical-layout metadata of a {@link ValueVector}. A layout describes one of
 * a small finite set of physical forms without using Java or Arrow ordinals:
 *
 * <ul>
 *   <li>{@code BOOLEAN}: bit-packed values over a validity-style LSB-first bitmap;
 *   <li>{@code FIXED_WIDTH}: little-endian values with a checked byte width;
 *   <li>{@code UTF8}: int32 offsets plus a cursor-grown byte data region;
 *   <li>{@code INTERNAL_ID}: named uint64 table-ID and offset components;
 *   <li>{@code LIST}: Arrow list: int32 offsets into one child with its own row domain;
 *   <li>{@code FIXED_LIST}: Arrow fixed-size list: one child covering {@code size} rows per parent
 *       row;
 *   <li>{@code STRUCT}: ordered named children covering the parent's row domain;
 *   <li>{@code DENSE_UNION}: Arrow dense union: int8 type IDs and int32 offsets into member
 *       children with independent row domains, plus an execution-only parent validity bitmap;
 *   <li>{@code UNSUPPORTED}: an extension form that every construction path rejects before any
 *       allocation.
 * </ul>
 *
 * <p>Nested layouts carry their complete child metadata: child layouts, field names, fixed-list
 * size, and union member IDs. It is never inferred from a physical type ID. Construction validates
 * the whole shape - depth at most {@link Limits#MAX_NESTING_DEPTH} (a scalar has depth zero and
 * each child edge adds one), no duplicate names, positive fixed-list size, 1 to 128 union members
 * with consecutive declaration-order IDs from zero, and no unsupported descendant - so an invalid
 * shape fails before any vector allocation. Depth and hash are cached, so metadata cost is
 * proportional to schema size and never to rows.
 *
 * <p>Sizing methods reject invalid capacities and overflow before any reservation is made. Two
 * layouts with the same form, byte width, nullability, unsupported kind, and child metadata are
 * equal, so layouts have stable value identities.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); no state, no buffers.
 */
public final class VectorLayout {

  /** Largest number of dense-union members; Arrow union type IDs are signed bytes. */
  public static final int MAX_UNION_MEMBERS = 128;

  /** The physical form of vectors carrying this layout. */
  public enum Form {
    BOOLEAN,
    FIXED_WIDTH,
    UTF8,
    INTERNAL_ID,
    LIST,
    FIXED_LIST,
    STRUCT,
    DENSE_UNION,
    UNSUPPORTED
  }

  private final Form form;
  private final int byteWidth;
  private final boolean nullable;
  private final String unsupportedKind;
  private final List<VectorLayout> children;
  private final List<String> names;
  private final int listSize;
  private final int depth;
  private final int nodeCount;
  private final int hash;

  private VectorLayout(Form form, int byteWidth, boolean nullable, String unsupportedKind) {
    this(form, byteWidth, nullable, unsupportedKind, List.of(), List.of(), 0);
  }

  private VectorLayout(
      Form form,
      int byteWidth,
      boolean nullable,
      String unsupportedKind,
      List<VectorLayout> children,
      List<String> names,
      int listSize) {
    this.form = form;
    this.byteWidth = byteWidth;
    this.nullable = nullable;
    this.unsupportedKind = unsupportedKind;
    this.children = children;
    this.names = names;
    this.listSize = listSize;
    int childDepth = -1;
    int nodes = 1;
    for (VectorLayout child : children) {
      childDepth = Math.max(childDepth, child.depth);
      nodes += child.nodeCount;
    }
    this.depth = childDepth + 1;
    this.nodeCount = nodes;
    if (depth > Limits.MAX_NESTING_DEPTH) {
      throw new IllegalArgumentException(
          "nested layout depth "
              + depth
              + " exceeds the maximum nesting depth "
              + Limits.MAX_NESTING_DEPTH);
    }
    this.hash = Objects.hash(form, byteWidth, nullable, unsupportedKind, children, names, listSize);
  }

  /** A layout for bit-packed Boolean values. */
  public static VectorLayout booleanLayout(boolean nullable) {
    return new VectorLayout(Form.BOOLEAN, 0, nullable, null);
  }

  /**
   * A layout for little-endian fixed-width values of {@code byteWidth} bytes, accepting any width
   * from 1 through 64.
   */
  public static VectorLayout fixedWidth(int byteWidth, boolean nullable) {
    if (byteWidth < 1 || byteWidth > Limits.MAX_FIXED_BYTE_WIDTH) {
      throw new IllegalArgumentException(
          "fixed byte width must be between 1 and "
              + Limits.MAX_FIXED_BYTE_WIDTH
              + ": "
              + byteWidth);
    }
    return new VectorLayout(Form.FIXED_WIDTH, byteWidth, nullable, null);
  }

  /** A layout for UTF-8 strings as int32 offsets plus cursor-grown byte data; non-nullable. */
  public static VectorLayout utf8() {
    return utf8(false);
  }

  /**
   * A layout for UTF-8 strings as int32 offsets plus cursor-grown byte data. A nullable layout
   * carries an Arrow-polarity validity bitmap so empty and null values stay distinguishable even
   * with a zero-length data region.
   */
  public static VectorLayout utf8(boolean nullable) {
    return new VectorLayout(Form.UTF8, 0, nullable, null);
  }

  /**
   * A layout for internal identifiers as named uint64 table-ID and offset components; non-nullable.
   */
  public static VectorLayout internalId() {
    return internalId(false);
  }

  /**
   * A layout for internal identifiers as named uint64 table-ID and offset components. A nullable
   * layout carries an Arrow-polarity validity bitmap.
   */
  public static VectorLayout internalId(boolean nullable) {
    return new VectorLayout(Form.INTERNAL_ID, 0, nullable, null);
  }

  /**
   * The nullable execution layout of a physical type: bit-packed booleans, fixed widths from the
   * contract table (16 little-endian bytes for {@code INT128} and {@code UINT128}, low word first,
   * the high word signed for {@code INT128}), UTF-8 strings, and internal IDs. Every other physical
   * type gets an unsupported layout named after it: a nested physical type ID alone never supplies
   * its child layouts.
   */
  public static VectorLayout forPhysicalType(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> booleanLayout(true);
      case INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          UINT128,
          INTERVAL,
          DOUBLE,
          FLOAT ->
          fixedWidth(type.width(), true);
      // Native stores JSON as a string chunk.
      case STRING, JSON -> utf8(true);
      case INTERNAL_ID -> internalId();
      case ANY, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, LIST, ARRAY, STRUCT, POINTER ->
          unsupported(type.name());
    };
  }

  /**
   * A layout for an extension form, or a nested physical type without its child metadata, that
   * every construction path rejects before allocating.
   */
  public static VectorLayout unsupported(String kind) {
    if (kind == null || kind.isBlank()) {
      throw new IllegalArgumentException("unsupported layout kind must be named");
    }
    return new VectorLayout(Form.UNSUPPORTED, 0, false, kind);
  }

  /**
   * A layout for an Arrow list: int32 offsets into one {@code child} whose row domain is
   * independent of the parent's. A nullable list carries a parent validity bitmap.
   *
   * @throws IllegalArgumentException for a missing child or a depth beyond {@link
   *     Limits#MAX_NESTING_DEPTH}
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     unsupported descendant, with the stable nested-vectors diagnostic
   */
  public static VectorLayout list(VectorLayout child, boolean nullable) {
    requireChild(child, "list child");
    return new VectorLayout(Form.LIST, 0, nullable, null, List.of(child), List.of(), 0);
  }

  /**
   * A layout for an Arrow fixed-size list ({@code ARRAY}): {@code size} child rows per parent row,
   * so the child covers {@code capacity * size} rows.
   *
   * @throws IllegalArgumentException for a nonpositive size, a missing or unsupported child, or a
   *     depth beyond {@link Limits#MAX_NESTING_DEPTH}
   */
  public static VectorLayout fixedList(VectorLayout child, int size, boolean nullable) {
    if (size < 1) {
      throw new IllegalArgumentException("fixed-list size must be positive: " + size);
    }
    requireChild(child, "fixed-list child");
    return new VectorLayout(Form.FIXED_LIST, 0, nullable, null, List.of(child), List.of(), size);
  }

  /**
   * A layout for an Arrow struct: ordered named children covering the parent's row domain. A struct
   * without fields is a valid storage shape.
   *
   * @throws IllegalArgumentException for mismatched, missing or duplicate names, a missing or
   *     unsupported child, or a depth beyond {@link Limits#MAX_NESTING_DEPTH}
   */
  public static VectorLayout struct(
      List<String> names, List<VectorLayout> children, boolean nullable) {
    List<String> fieldNames = checkedNames(names, children, "struct");
    return new VectorLayout(Form.STRUCT, 0, nullable, null, List.copyOf(children), fieldNames, 0);
  }

  /**
   * A layout for an Arrow dense union with members in declaration order and type IDs {@code 0, 1,
   * ...}. A dense union is always nullable: it carries an execution-only parent validity bitmap so
   * a null union is distinguishable from a valid union with a null active member value. A null row
   * references a null value of member zero, so export can publish type IDs and offsets without a
   * validity buffer.
   *
   * @throws IllegalArgumentException for zero or more than {@link #MAX_UNION_MEMBERS} members,
   *     mismatched, missing or duplicate names, a missing or unsupported member, or a depth beyond
   *     {@link Limits#MAX_NESTING_DEPTH}
   */
  public static VectorLayout denseUnion(List<String> names, List<VectorLayout> members) {
    if (members == null || members.isEmpty()) {
      throw new IllegalArgumentException("a dense union needs at least one member");
    }
    if (members.size() > MAX_UNION_MEMBERS) {
      throw new IllegalArgumentException(
          "a dense union has at most " + MAX_UNION_MEMBERS + " members, got " + members.size());
    }
    List<String> memberNames = checkedNames(names, members, "union");
    return new VectorLayout(Form.DENSE_UNION, 0, true, null, List.copyOf(members), memberNames, 0);
  }

  /**
   * A dense-union layout with explicit member type IDs, which must be the consecutive
   * declaration-order IDs {@code 0, 1, ...}; see {@link #denseUnion(List, List)}.
   */
  public static VectorLayout denseUnion(
      List<String> names, List<VectorLayout> members, int[] typeIds) {
    if (typeIds == null || members == null || typeIds.length != members.size()) {
      throw new IllegalArgumentException("union type IDs must match the members one to one");
    }
    for (int i = 0; i < typeIds.length; i++) {
      if (typeIds[i] != i) {
        throw new IllegalArgumentException(
            "union type IDs must be consecutive from zero in declaration order; member "
                + i
                + " has ID "
                + typeIds[i]);
      }
    }
    return denseUnion(names, members);
  }

  private static void requireChild(VectorLayout child, String role) {
    if (child == null) {
      throw new IllegalArgumentException(role + " is missing");
    }
    if (!child.isSupported()) {
      NestedVectors.reject(child.unsupportedKind + " as " + role);
    }
  }

  private static List<String> checkedNames(
      List<String> names, List<VectorLayout> children, String kind) {
    if (names == null || children == null || names.size() != children.size()) {
      throw new IllegalArgumentException(kind + " names must match the children one to one");
    }
    Set<String> seen = new HashSet<>();
    List<String> copy = new ArrayList<>(names.size());
    for (int i = 0; i < names.size(); i++) {
      String name = names.get(i);
      // Native names a union member after its argument's alias, which may be empty
      // (union_value(5) is UNION( INT64)), so an empty name is a valid name.
      if (name == null) {
        throw new IllegalArgumentException(kind + " child " + i + " has no name");
      }
      if (!seen.add(name)) {
        throw new IllegalArgumentException(kind + " has the duplicate child name " + name);
      }
      requireChild(children.get(i), kind + " child " + name);
      copy.add(name);
    }
    return List.copyOf(copy);
  }

  /** Whether this is a nested form with child layouts. */
  public boolean isNested() {
    return switch (form) {
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> true;
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED -> false;
    };
  }

  /** The ordered child layouts; empty for scalar forms. */
  public List<VectorLayout> children() {
    return children;
  }

  /** The child layout at {@code index}. */
  public VectorLayout child(int index) {
    return children.get(index);
  }

  /** The number of child layouts. */
  public int childCount() {
    return children.size();
  }

  /** The ordered struct field or union member names; empty for every other form. */
  public List<String> names() {
    return names;
  }

  /**
   * The fixed-list size; only defined for {@link Form#FIXED_LIST}.
   *
   * @throws IllegalStateException for every other form
   */
  public int listSize() {
    if (form != Form.FIXED_LIST) {
      throw new IllegalStateException("list size is only defined for FIXED_LIST, got " + form);
    }
    return listSize;
  }

  /** The root-to-leaf depth: zero for scalar layouts, one more than the deepest child otherwise. */
  public int depth() {
    return depth;
  }

  /** The number of layout nodes in this shape, this node included. */
  public int nodeCount() {
    return nodeCount;
  }

  /** The physical form. */
  public Form form() {
    return form;
  }

  /**
   * The fixed byte width; only defined for {@link Form#FIXED_WIDTH}.
   *
   * @throws IllegalStateException for every other form
   */
  public int byteWidth() {
    if (form != Form.FIXED_WIDTH) {
      throw new IllegalStateException("byte width is only defined for FIXED_WIDTH, got " + form);
    }
    return byteWidth;
  }

  /** Whether vectors of this layout carry an Arrow-polarity validity buffer. */
  public boolean nullable() {
    return nullable;
  }

  /**
   * The named nested/extension kind; only defined for {@link Form#UNSUPPORTED}.
   *
   * @throws IllegalStateException for every other form
   */
  public String unsupportedKind() {
    if (form != Form.UNSUPPORTED) {
      throw new IllegalStateException(
          "unsupported kind is only defined for UNSUPPORTED, got " + form);
    }
    return unsupportedKind;
  }

  /** Whether vectors of this layout can be allocated at all. */
  public boolean isSupported() {
    return form != Form.UNSUPPORTED;
  }

  /** Rejects capacities below one or above one billion before any sizing or reservation. */
  public static void checkCapacity(int capacity) {
    if (capacity < 1 || capacity > Limits.MAX_VECTOR_CAPACITY) {
      throw new IllegalArgumentException(
          "capacity must be between 1 and " + Limits.MAX_VECTOR_CAPACITY + ": " + capacity);
    }
  }

  /**
   * Rejects child-domain capacities below zero or above one billion. Only the internal child
   * domains of nested vectors may be empty; top-level vectors and batches keep a positive capacity.
   */
  public static void checkChildCapacity(int capacity) {
    if (capacity < 0 || capacity > Limits.MAX_VECTOR_CAPACITY) {
      throw new IllegalArgumentException(
          "child capacity must be between 0 and " + Limits.MAX_VECTOR_CAPACITY + ": " + capacity);
    }
  }

  /**
   * The byte size of the fixed-width data region, the Boolean value bitmap, or the dense-union int8
   * type-ID buffer. UTF-8 data is cursor-grown, internal-ID vectors have named components instead,
   * and lists and structs keep their values in children, so those forms have no fixed data region.
   *
   * @throws IllegalStateException for every form without a fixed data region
   */
  public long dataBytes(int capacity) {
    checkCapacity(capacity);
    return domainDataBytes(capacity);
  }

  /** {@link #dataBytes} for a child domain that may be empty. */
  long domainDataBytes(int capacity) {
    checkChildCapacity(capacity);
    return switch (form) {
      case FIXED_WIDTH -> MemorySizes.checkedMultiply((long) capacity, byteWidth);
      case BOOLEAN -> (capacity + 7L) >>> 3;
      case DENSE_UNION -> capacity;
      case UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, UNSUPPORTED ->
          throw new IllegalStateException("no fixed data region for " + form + " layouts");
    };
  }

  /** The byte size of the Arrow-polarity validity bitmap; zero for non-nullable layouts. */
  public long validityBytes(int capacity) {
    checkCapacity(capacity);
    return domainValidityBytes(capacity);
  }

  /** {@link #validityBytes} for a child domain that may be empty. */
  long domainValidityBytes(int capacity) {
    checkChildCapacity(capacity);
    return nullable ? ((capacity + 7L) >>> 3) : 0;
  }

  /**
   * The bytes the engine allocates for the validity bitmap of a domain of {@code capacity} rows:
   * {@link #domainValidityBytes} and {@link Validity#PADDING_BYTES} zero bytes, so kernels load its
   * words without an end-of-buffer path; zero for non-nullable layouts.
   */
  long domainValidityAllocationBytes(int capacity) {
    checkChildCapacity(capacity);
    return nullable ? Validity.paddedBytes(capacity) : 0;
  }

  /**
   * The bytes the engine allocates for the fixed data region: {@link #domainDataBytes}, and for a
   * Boolean value bitmap also {@link Validity#PADDING_BYTES} zero bytes, like a validity bitmap.
   */
  long domainDataAllocationBytes(int capacity) {
    checkChildCapacity(capacity);
    return form == Form.BOOLEAN ? Validity.paddedBytes(capacity) : domainDataBytes(capacity);
  }

  /**
   * The byte size of the int32 offset region: {@code capacity + 1} entries for UTF-8 and lists,
   * {@code capacity} entries for dense unions, and zero for every other form.
   */
  public long offsetBytes(int capacity) {
    checkCapacity(capacity);
    return domainOffsetBytes(capacity);
  }

  /** {@link #offsetBytes} for a child domain that may be empty. */
  long domainOffsetBytes(int capacity) {
    checkChildCapacity(capacity);
    return switch (form) {
      case UTF8, LIST -> MemorySizes.checkedMultiply(capacity + 1L, 4L);
      case DENSE_UNION -> MemorySizes.checkedMultiply((long) capacity, 4L);
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, FIXED_LIST, STRUCT, UNSUPPORTED -> 0;
    };
  }

  /** The byte size of the internal-ID table-ID component; zero for every other form. */
  public long tableIdBytes(int capacity) {
    checkCapacity(capacity);
    return domainIdBytes(capacity);
  }

  /** The byte size of the internal-ID offset component; zero for every other form. */
  public long idOffsetBytes(int capacity) {
    checkCapacity(capacity);
    return domainIdBytes(capacity);
  }

  /** The byte size of one internal-ID component for a child domain that may be empty. */
  long domainIdBytes(int capacity) {
    checkChildCapacity(capacity);
    return form == Form.INTERNAL_ID ? MemorySizes.checkedMultiply((long) capacity, 8L) : 0;
  }

  /**
   * The checked row capacity of the child at {@code index} for a vector of {@code capacity} rows:
   * the parent capacity for struct fields, {@code capacity * size} for a fixed list, and {@code
   * initialChildCapacity} for the independent domains of lists and union members.
   *
   * @throws IllegalArgumentException if the product overflows the vector capacity limit
   */
  public int childCapacity(int index, int capacity, int initialChildCapacity) {
    checkChildCapacity(capacity);
    Objects.checkIndex(index, children.size());
    return switch (form) {
      case STRUCT -> capacity;
      case FIXED_LIST -> {
        long rows = MemorySizes.checkedMultiply((long) capacity, listSize);
        if (rows > Limits.MAX_VECTOR_CAPACITY) {
          throw new IllegalArgumentException(
              "fixed-list child of "
                  + capacity
                  + " rows of size "
                  + listSize
                  + " exceeds the vector capacity limit "
                  + Limits.MAX_VECTOR_CAPACITY);
        }
        yield (int) rows;
      }
      case LIST, DENSE_UNION -> {
        checkChildCapacity(initialChildCapacity);
        yield initialChildCapacity;
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new AssertionError("scalar layouts have no children");
    };
  }

  /**
   * Whether {@code other} has this layout's shape at every node - form, width, list size, names,
   * children - regardless of nullability.
   */
  public boolean sameShape(VectorLayout other) {
    if (this == other) {
      return true;
    }
    if (form != other.form
        || byteWidth != other.byteWidth
        || listSize != other.listSize
        || !names.equals(other.names)
        || !java.util.Objects.equals(unsupportedKind, other.unsupportedKind)
        || children.size() != other.children.size()) {
      return false;
    }
    for (int i = 0; i < children.size(); i++) {
      if (!children.get(i).sameShape(other.children.get(i))) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof VectorLayout layout)) {
      return false;
    }
    return hash == layout.hash
        && form == layout.form
        && byteWidth == layout.byteWidth
        && nullable == layout.nullable
        && listSize == layout.listSize
        && Objects.equals(unsupportedKind, layout.unsupportedKind)
        && names.equals(layout.names)
        && children.equals(layout.children);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public String toString() {
    return "VectorLayout["
        + form
        + (form == Form.FIXED_WIDTH ? " width=" + byteWidth : "")
        + (nullable ? " nullable" : "")
        + (form == Form.UNSUPPORTED ? " kind=" + unsupportedKind : "")
        + (form == Form.FIXED_LIST ? " size=" + listSize : "")
        + (names.isEmpty() ? "" : " names=" + names)
        + (children.isEmpty() ? "" : " children=" + children)
        + "]";
  }
}
