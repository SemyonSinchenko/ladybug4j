package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * The structural helpers behind the path definitions of {@link NestedDefinitions}, over borrowed
 * {@link ValueAccess} operands of admitted types: a path is a {@code RECURSIVE_REL} struct of
 * {@code _NODES} (child 0) and {@code _RELS} (child 1), each a list of node or relationship structs
 * whose {@code _ID} is field 0 of a node and field 3 of a relationship.
 *
 * <p>Semantics, pinned to Ladybug {@code v0.22.1} ({@code src/function/path}): {@code is_trail} is
 * true exactly when no relationship {@code _ID} repeats in {@code _RELS}, {@code is_acyclic} when
 * no node {@code _ID} repeats in {@code _NODES}; {@code properties(list, key)} is the list of the
 * key's field of every element, in element order, nulls kept.
 *
 * <p>Uniqueness is a pairwise scan over the borrowed ID buffers: it allocates nothing, and a path's
 * elements are bounded by its pattern (at most 30 hops per recursive segment).
 *
 * <p>Lifetime: stateless utility.
 */
public final class PathKernels {

  /** The {@code _ID} field of a node element. */
  static final int NODE_ID_FIELD = 0;

  /** The {@code _ID} field of a relationship element. */
  static final int REL_ID_FIELD = 3;

  private PathKernels() {}

  /**
   * Native {@code PathExpressionEvaluator::evaluate} at {@code position}: the relationships of
   * every fixed relationship segment and recursive segment in pattern order, then the nodes of
   * every node segment and every recursive segment's intermediate nodes; a path without
   * relationships holds only its first node.
   *
   * <p>Unlike native, a path with a missing segment is null (returns {@code false}): a null node or
   * fixed relationship value, one whose {@code _ID} is null (a null-extended optional leg), or a
   * null recursive relationship. Native returns the partial path instead.
   */
  public static boolean pathPack(ArgumentAccess segments, PathWriter out, int position) {
    for (int s = 0; s < segments.count(); s++) {
      if (missing(segments.access(s).view(), segments.row(s, position), out.kind(s))) {
        return false;
      }
    }
    out.begin(position);
    int rels = 0;
    for (int s = 0; s < segments.count(); s++) {
      int row = segments.row(s, position);
      switch (out.kind(s)) {
        case PathWriter.REL -> {
          out.appendRel(s, segments.access(s).view(), row);
          rels++;
        }
        case PathWriter.RECURSIVE -> {
          VectorView list = segments.access(s).view().child(1);
          VectorView elements = list.child(0);
          for (int e = list.listStart(row); e < list.listEnd(row); e++) {
            out.appendRel(s, elements, e);
            rels++;
          }
        }
        default -> {}
      }
    }
    for (int s = 0; s < segments.count(); s++) {
      int row = segments.row(s, position);
      switch (out.kind(s)) {
        case PathWriter.NODE -> out.appendNode(s, segments.access(s).view(), row);
        case PathWriter.RECURSIVE -> {
          VectorView list = segments.access(s).view().child(0);
          VectorView elements = list.child(0);
          for (int e = list.listStart(row); e < list.listEnd(row); e++) {
            out.appendNode(s, elements, e);
          }
        }
        default -> {}
      }
      if (rels == 0) {
        break;
      }
    }
    out.end(position);
    return true;
  }

  private static boolean missing(VectorView segment, int row, int kind) {
    if (!segment.isValid(row)) {
      return true;
    }
    return switch (kind) {
      case PathWriter.NODE -> !segment.child(NODE_ID_FIELD).isValid(row);
      case PathWriter.REL -> !segment.child(REL_ID_FIELD).isValid(row);
      default -> false;
    };
  }

  /** Whether no element {@code _ID} of the path's list {@code child} repeats. */
  public static boolean distinctIds(ValueAccess path, int row, int child, int idField) {
    VectorView list = path.child(child);
    int start = list.listStart(row);
    int end = list.listEnd(row);
    VectorView ids = list.child(0).child(idField);
    for (int i = start; i < end; i++) {
      long table = ids.tableIdAt(i);
      long offset = ids.offsetAt(i);
      for (int j = i + 1; j < end; j++) {
        if (ids.offsetAt(j) == offset && ids.tableIdAt(j) == table) {
          return false;
        }
      }
    }
    return true;
  }

  /** {@code is_trail}: no relationship {@code _ID} repeats. */
  public static boolean isTrail(ValueAccess path, int row) {
    return distinctIds(path, row, 1, REL_ID_FIELD);
  }

  /** {@code is_acyclic}: no node {@code _ID} repeats. */
  public static boolean isAcyclic(ValueAccess path, int row) {
    return distinctIds(path, row, 0, NODE_ID_FIELD);
  }

  /**
   * {@code properties(list, key)}: the list of the selected element field ({@link
   * ValueAccess#selectElementChild}) of every element of the graph list at {@code row}.
   */
  public static boolean properties(ValueAccess list, int row, ListWriter out, int position) {
    out.begin(position);
    out.appendElements(list.selectedElementChild(), list.start(row), list.size(row));
    out.end(position);
    return true;
  }
}
