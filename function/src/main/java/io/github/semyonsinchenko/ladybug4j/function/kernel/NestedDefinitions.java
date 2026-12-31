package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;

/**
 * The per-value definitions of the struct, map and union functions: one per overload, over the
 * overload's physical inputs. A struct, map, or union operand, and an argument a struct or union
 * receives whole, is a borrowed {@link ValueAccess} plus its primitive row; scalar operands are
 * primitives or byte ranges, as in every other definition. The literal key of {@code
 * STRUCT_EXTRACT} and {@code UNION_EXTRACT} is bound once into its operand's access ({@link
 * ValueAccess#selectChild}), so its bytes are passed but not read per row. A definition producing a
 * value writes it at the primitive {@code position} through the batch's borrowed writer and returns
 * whether the written value is valid. Definitions hold no state and own nothing; the structural
 * work is in {@link NestedKernels}.
 *
 * <p>Shape rule: as for every {@code *Definitions} class, checked by the kernel body extractor.
 */
public final class NestedDefinitions {

  private NestedDefinitions() {}

  public static boolean structPack(ArgumentAccess arguments, StructWriter out, int position) {
    return NestedKernels.structPack(arguments, out, position);
  }

  /** A node or relationship value of its field operands, null where its {@code _ID} is null. */
  public static boolean patternPack(ArgumentAccess arguments, StructWriter out, int position) {
    return NestedKernels.patternPack(arguments, out, position);
  }

  /**
   * The one-argument {@code PROPERTIES}: a struct of the field operands after the first, null where
   * the first operand, the value's {@code _ID} or the value itself, is null.
   */
  public static boolean propertiesPack(ArgumentAccess arguments, StructWriter out, int position) {
    return NestedKernels.propertiesPack(arguments, out, position);
  }

  /** Native {@code OFFSET}: the offset half of an internal ID. */
  public static long offset(long tableId, long offset) {
    return offset;
  }

  /** The {@code _LABEL} rewrite: the table-indexed label of the given internal ID. */
  public static boolean label(
      long tableId,
      long offset,
      ValueAccess labels,
      int labelsRow,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return NestedKernels.label(tableId, offset, labels, labelsRow, out, position, errors);
  }

  /** The invariant failure of a table ID outside the label list. */
  public static FunctionValueException labelFailure(
      long tableId, long offset, ValueAccess labels, int labelsRow, ValueWriter out, int position) {
    return NestedKernels.labelFailure(tableId);
  }

  public static boolean structExtract(
      ValueAccess struct,
      int row,
      MemorySegment key,
      long keyOffset,
      int keyLength,
      ValueWriter out,
      int position) {
    return NestedKernels.structExtract(struct, row, out, position);
  }

  /** The path evaluator's assembly of a path value from its segments, in pattern order. */
  public static boolean pathPack(ArgumentAccess arguments, PathWriter out, int position) {
    return PathKernels.pathPack(arguments, out, position);
  }

  /** {@code NODES}: the path's {@code _NODES} list, selected as child 0. */
  public static boolean pathNodes(ValueAccess path, int row, ValueWriter out, int position) {
    return NestedKernels.structExtract(path, row, out, position);
  }

  /** {@code RELS}: the path's {@code _RELS} list, selected as child 1. */
  public static boolean pathRels(ValueAccess path, int row, ValueWriter out, int position) {
    return NestedKernels.structExtract(path, row, out, position);
  }

  public static boolean isTrail(ValueAccess path, int row) {
    return PathKernels.isTrail(path, row);
  }

  public static boolean isAcyclic(ValueAccess path, int row) {
    return PathKernels.isAcyclic(path, row);
  }

  /** {@code PROPERTIES(list, key)}: the key is bound once into the list access's element field. */
  public static boolean properties(
      ValueAccess list,
      int row,
      MemorySegment key,
      long keyOffset,
      int keyLength,
      ListWriter out,
      int position) {
    return PathKernels.properties(list, row, out, position);
  }

  public static boolean unionValue(ValueAccess value, int row, UnionWriter out, int position) {
    return NestedKernels.unionValue(value, row, out, position);
  }

  public static boolean unionTag(ValueAccess union, int row, ValueWriter out, int position) {
    return NestedKernels.unionTag(union, row, out, position);
  }

  public static boolean unionExtract(
      ValueAccess union,
      int row,
      MemorySegment key,
      long keyOffset,
      int keyLength,
      ValueWriter out,
      int position) {
    return NestedKernels.unionExtract(union, row, out, position);
  }

  public static boolean mapCreate(
      ValueAccess keys,
      int keyRow,
      ValueAccess values,
      int valueRow,
      ListWriter out,
      int position,
      ErrorSink errors) {
    return NestedKernels.mapCreate(keys, keyRow, values, valueRow, out, position, errors);
  }

  public static FunctionValueException mapCreateFailure(
      ValueAccess keys,
      int keyRow,
      ValueAccess values,
      int valueRow,
      ListWriter out,
      int position) {
    return NestedKernels.mapCreateFailure();
  }

  public static boolean mapKeys(ValueAccess map, int row, ListWriter out, int position) {
    return NestedKernels.mapKeys(map, row, out, position);
  }

  public static boolean mapValues(ValueAccess map, int row, ListWriter out, int position) {
    return NestedKernels.mapValues(map, row, out, position);
  }

  public static boolean mapExtractBool(
      ValueAccess map, int row, boolean key, ListWriter out, int position) {
    return NestedKernels.mapExtractBool(map, row, key, out, position);
  }

  public static boolean mapExtractInt64(
      ValueAccess map, int row, long key, ListWriter out, int position) {
    return NestedKernels.mapExtractInt64(map, row, key, out, position);
  }

  public static boolean mapExtractInt32(
      ValueAccess map, int row, int key, ListWriter out, int position) {
    return NestedKernels.mapExtractInt32(map, row, key, out, position);
  }

  public static boolean mapExtractString(
      ValueAccess map,
      int row,
      MemorySegment data,
      long offset,
      int length,
      ListWriter out,
      int position) {
    return NestedKernels.mapExtractString(map, row, data, offset, length, out, position);
  }

  public static boolean mapExtractInternalId(
      ValueAccess map, int row, long tableId, long offset, ListWriter out, int position) {
    return NestedKernels.mapExtractInternalId(map, row, tableId, offset, out, position);
  }

  public static boolean mapExtractInterval(
      ValueAccess map, int row, long word0, long micros, ListWriter out, int position) {
    return NestedKernels.mapExtractInterval(map, row, word0, micros, out, position);
  }

  public static boolean mapExtractNested(
      ValueAccess map,
      int row,
      ValueAccess key,
      int keyRow,
      NestedComparator comparator,
      ListWriter out,
      int position) {
    return NestedKernels.mapExtractNested(map, row, key, keyRow, comparator, out, position);
  }

  public static boolean equals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return NestedKernels.equal(left, leftRow, right, rightRow, comparator);
  }

  public static boolean notEquals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return !NestedKernels.equal(left, leftRow, right, rightRow, comparator);
  }

  public static boolean lessThan(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return !(NestedKernels.greater(left, leftRow, right, rightRow, comparator)
        || NestedKernels.equal(left, leftRow, right, rightRow, comparator));
  }

  public static boolean lessThanEquals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return !NestedKernels.greater(left, leftRow, right, rightRow, comparator);
  }

  public static boolean greaterThan(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return NestedKernels.greater(left, leftRow, right, rightRow, comparator);
  }

  public static boolean greaterThanEquals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return NestedKernels.greater(left, leftRow, right, rightRow, comparator)
        || NestedKernels.equal(left, leftRow, right, rightRow, comparator);
  }
}
