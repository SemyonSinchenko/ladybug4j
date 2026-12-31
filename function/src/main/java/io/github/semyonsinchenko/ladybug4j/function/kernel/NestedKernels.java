package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;

/**
 * The structural helpers behind the per-value struct, map and union definitions of {@link
 * NestedDefinitions}: one method per operation, over borrowed {@link ValueAccess} operands and the
 * batch's output cursor. Key equality composes the scalar {@link ComparisonDefinitions} for leaf
 * keys and {@link NestedComparator} for nested ones; value movement composes {@link ListWriter},
 * {@link StructWriter}, {@link UnionWriter}, and {@link ValueWriter}, which compose the shared
 * nested copies. Each call works on one row, so a dispatch happens per row or per entry range,
 * never per copied value of a range.
 *
 * <p>Semantics, pinned to Ladybug {@code v0.22.1} ({@code src/function/struct}, {@code
 * src/function/map}, {@code src/function/union}): a packed struct is valid and keeps its arguments'
 * nulls; a map pairs equal-length key and value lists in order, keeping duplicate and null keys
 * (native's key check is off by default), and fails with {@code Unaligned key list and value list.}
 * otherwise; map extraction returns, in entry order, the value of every entry whose non-null key
 * equals the argument; a union value is a valid one-member union whose member keeps its argument's
 * null; a union's tag is its active member's name. Two recorded divergences keep information native
 * loses: map keys and values keep fixed-width nulls (native writes 0), and extracting an inactive
 * union member gives null (native returns the stored inactive bytes).
 *
 * <p>Lifetime: stateless utility.
 */
public final class NestedKernels {

  private NestedKernels() {}

  // ---------------------------------------------------------------------------------------------
  // Structs.

  /** A valid struct of every argument at {@code position}, null arguments as null fields. */
  public static boolean structPack(ArgumentAccess arguments, StructWriter out, int position) {
    out.begin(position);
    for (int i = 0; i < arguments.count(); i++) {
      out.writeField(i, arguments.access(i), arguments.row(i, position), position);
    }
    out.end(position);
    return true;
  }

  /**
   * Native {@code PatternExpressionEvaluator}: a node or relationship value of every field operand
   * at {@code position}, or null, with placeholder fields, where the {@code _ID} operand ({@link
   * StructWriter#idField}) is null. Null property operands become null fields of a valid value.
   */
  public static boolean patternPack(ArgumentAccess arguments, StructWriter out, int position) {
    int id = out.idField();
    if (!arguments.access(id).view().isValid(arguments.row(id, position))) {
      return false;
    }
    return structPack(arguments, out, position);
  }

  /**
   * The one-argument {@code PROPERTIES}: null where operand 0 is null, else a struct whose field
   * {@code i} is operand {@code i + 1} at {@code position}, null fields included.
   */
  public static boolean propertiesPack(ArgumentAccess arguments, StructWriter out, int position) {
    if (!arguments.access(0).view().isValid(arguments.row(0, position))) {
      return false;
    }
    out.begin(position);
    for (int i = 1; i < arguments.count(); i++) {
      out.writeField(i - 1, arguments.access(i), arguments.row(i, position), position);
    }
    out.end(position);
    return true;
  }

  /** The selected field of the valid struct at {@code row}, null included. */
  public static boolean structExtract(ValueAccess struct, int row, ValueWriter out, int position) {
    VectorView field = struct.selected();
    out.copy(field, row, position);
    return field.isValid(row);
  }

  /**
   * The label at {@code tableId} in the table-indexed list at {@code labelsRow}, written to {@code
   * position}: the {@code _LABEL} rewrite. An ID outside the list is an invariant failure.
   */
  public static boolean label(
      long tableId,
      long offset,
      ValueAccess labels,
      int labelsRow,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    if (tableId < 0 || tableId >= labels.size(labelsRow)) {
      errors.fail();
      return false;
    }
    VectorView elements = labels.elements();
    int element = labels.start(labelsRow) + (int) tableId;
    if (!elements.isValid(element)) {
      out.setNull(position);
      return true;
    }
    long start = elements.utf8Start(element);
    out.copyUtf8(elements.data(), start, (int) (elements.utf8End(element) - start), position);
    return true;
  }

  /** The deterministic invariant failure of a label table ID outside its list. */
  public static FunctionValueException labelFailure(long tableId) {
    return FunctionValueException.runtime(
        "LABEL table ID " + tableId + " is outside the label list.");
  }

  // ---------------------------------------------------------------------------------------------
  // Unions.

  /** The valid one-member union holding {@code value}'s row, null included. */
  public static boolean unionValue(ValueAccess value, int row, UnionWriter out, int position) {
    out.write(0, value, row, position);
    return true;
  }

  /** The active member's name of the valid union at {@code row}. */
  public static boolean unionTag(ValueAccess union, int row, ValueWriter out, int position) {
    int member = union.tag(row);
    out.copyUtf8(
        union.memberNames(),
        union.memberNameStart(member),
        union.memberNameLength(member),
        position);
    return true;
  }

  /**
   * The selected member's value when it is the active member of the valid union at {@code row},
   * else null (a recorded divergence: native returns the stored inactive bytes).
   */
  public static boolean unionExtract(ValueAccess union, int row, ValueWriter out, int position) {
    if (union.tagSelected()) {
      // UNION_EXTRACT(u, 'tag'): the UINT16 tag of a valid union row.
      out.setShort(position, (short) union.tag(row));
      return true;
    }
    if (union.tag(row) != union.selectedIndex()) {
      return false;
    }
    VectorView member = union.selected();
    int memberRow = union.memberRow(row);
    out.copy(member, memberRow, position);
    return member.isValid(memberRow);
  }

  // ---------------------------------------------------------------------------------------------
  // Maps.

  /**
   * The map pairing the key list at {@code keyRow} with the value list at {@code valueRow}, or a
   * failure for lists of different lengths.
   */
  public static boolean mapCreate(
      ValueAccess keys,
      int keyRow,
      ValueAccess values,
      int valueRow,
      ListWriter out,
      int position,
      ErrorSink errors) {
    int size = keys.size(keyRow);
    if (size != values.size(valueRow)) {
      errors.fail();
      return false;
    }
    out.begin(position);
    out.appendEntries(keys, keys.start(keyRow), values, values.start(valueRow), size);
    out.end(position);
    return true;
  }

  /** The native error of a failed map creation. */
  public static FunctionValueException mapCreateFailure() {
    return FunctionValueException.runtime("Unaligned key list and value list.");
  }

  /** The keys of the map at {@code row}, in entry order, nulls kept. */
  public static boolean mapKeys(ValueAccess map, int row, ListWriter out, int position) {
    out.begin(position);
    out.appendElements(map.elements().child(0), map.start(row), map.size(row));
    out.end(position);
    return true;
  }

  /** The values of the map at {@code row}, in entry order, nulls kept. */
  public static boolean mapValues(ValueAccess map, int row, ListWriter out, int position) {
    out.begin(position);
    out.appendElements(map.elements().child(1), map.start(row), map.size(row));
    out.end(position);
    return true;
  }

  public static boolean mapExtractBool(
      ValueAccess map, int row, boolean key, ListWriter out, int position) {
    VectorView keys = map.elements().child(0);
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (keys.isValid(entry) && ComparisonDefinitions.equalsBool(keys.getBoolean(entry), key)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  public static boolean mapExtractInt64(
      ValueAccess map, int row, long key, ListWriter out, int position) {
    VectorView keys = map.elements().child(0);
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (keys.isValid(entry) && ComparisonDefinitions.equalsInt64(keys.getLong(entry), key)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  public static boolean mapExtractInt32(
      ValueAccess map, int row, int key, ListWriter out, int position) {
    VectorView keys = map.elements().child(0);
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (keys.isValid(entry) && ComparisonDefinitions.equalsInt32(keys.getInt(entry), key)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  public static boolean mapExtractString(
      ValueAccess map,
      int row,
      MemorySegment data,
      long offset,
      int length,
      ListWriter out,
      int position) {
    VectorView keys = map.elements().child(0);
    MemorySegment bytes = keys.data();
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (!keys.isValid(entry)) {
        continue;
      }
      long keyStart = keys.utf8Start(entry);
      int keyLength = (int) (keys.utf8End(entry) - keyStart);
      if (ComparisonDefinitions.equalsString(bytes, keyStart, keyLength, data, offset, length)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  public static boolean mapExtractInternalId(
      ValueAccess map, int row, long tableId, long offset, ListWriter out, int position) {
    VectorView keys = map.elements().child(0);
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (keys.isValid(entry)
          && ComparisonDefinitions.equalsInternalId(
              keys.tableIdAt(entry), keys.offsetAt(entry), tableId, offset)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  /** The values of the entries whose key equals the interval under the normalized rule. */
  public static boolean mapExtractInterval(
      ValueAccess map, int row, long word0, long micros, ListWriter out, int position) {
    VectorView keys = map.elements().child(0);
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (keys.isValid(entry)
          && IntervalDefinitions.equalsInterval(
              keys.int128Low(entry), keys.int128High(entry), word0, micros)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  public static boolean mapExtractNested(
      ValueAccess map,
      int row,
      ValueAccess key,
      int keyRow,
      NestedComparator comparator,
      ListWriter out,
      int position) {
    VectorView keys = map.elements().child(0);
    int start = map.start(row);
    int size = map.size(row);
    int[] matches = out.positionScratch(size);
    int count = 0;
    for (int i = 0; i < size; i++) {
      int entry = start + i;
      if (keys.isValid(entry) && comparator.equalAt(keys, entry, key, keyRow)) {
        matches[count++] = entry;
      }
    }
    return appendMatches(map, matches, count, out, position);
  }

  /** The list of the values at the matching entry rows, in entry order. */
  private static boolean appendMatches(
      ValueAccess map, int[] matches, int count, ListWriter out, int position) {
    out.begin(position);
    out.appendPositions(map.elements().child(1), matches, count);
    out.end(position);
    return true;
  }

  // ---------------------------------------------------------------------------------------------
  // Whole-value comparisons, as native's operators compose Equals and GreaterThan.

  public static boolean equal(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return comparator.nativeEqual(left, leftRow, right, rightRow);
  }

  public static boolean greater(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return comparator.compare(left, leftRow, right, rightRow) > 0;
  }
}
