package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import java.util.Objects;

/**
 * A physical access form that is logically legal for one operator but not chosen by the planner.
 * The operator's own form (node scan, extend, hash join, aggregate) is always the default; the
 * optimizer and physical mapper select among the candidates using statistics and index
 * availability, which the planner does not see.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public sealed interface PhysicalAlternative {

  /** Stable rendering for explain output. */
  String render();

  /**
   * A primary-key equality with a non-null literal or a query parameter, which native's filter
   * push-down treats as a constant: a single-table scan may become a primary-key index lookup, and
   * a scan of several tables whose key is the primary key of each may read only the windows of its
   * lookups ({@link PrimaryKeyWindows}). A parameter key is read per execution, so the plan holds
   * no value. Whether the index is native, rebuilt, or unavailable is decided later.
   */
  record PrimaryKeyLookupCandidate(PropertyExpression key, BoundExpression value)
      implements PhysicalAlternative {

    public PrimaryKeyLookupCandidate {
      Objects.requireNonNull(key, "key");
      if (!isLookupKey(value)) {
        throw new IllegalArgumentException("not a lookup key: " + value);
      }
    }

    @Override
    public String render() {
      return "PrimaryKeyLookup(" + key.uniqueName() + "=" + value.render() + ")";
    }
  }

  /**
   * The chosen form of a {@link PrimaryKeyLookupCandidate} on a scan of several tables: the scan
   * looks {@code value} up in the primary-key index of each table, every one with access mode
   * {@code mode}, and reads only the aligned window holding each found node. The equality stays a
   * filter above the scan, so the plan's conjuncts are unchanged. Native scans every table instead.
   */
  record PrimaryKeyWindows(PropertyExpression key, BoundExpression value, IndexAccessMode mode)
      implements PhysicalAlternative {

    public PrimaryKeyWindows {
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(mode, "mode");
      if (!isLookupKey(value)) {
        throw new IllegalArgumentException("not a lookup key: " + value);
      }
    }

    @Override
    public String render() {
      return "PrimaryKeyWindows(" + key.uniqueName() + "=" + value.render() + ") mode=" + mode;
    }
  }

  /** Whether {@code value} can key a primary-key lookup: a non-null literal or a parameter. */
  static boolean isLookupKey(BoundExpression value) {
    return value instanceof LiteralExpression literal && !literal.isNull()
        || value instanceof ParameterExpression;
  }

  /** The extension may read packed CSR adjacency (native {@code LogicalPackedExtend}). */
  record PackedExtendCandidate() implements PhysicalAlternative {
    @Override
    public String render() {
      return "PackedExtend";
    }
  }

  /** A two-key cycle-closing hash join may instead intersect adjacency at this node. */
  record IntersectCandidate(PropertyExpression intersectNodeId) implements PhysicalAlternative {

    public IntersectCandidate {
      Objects.requireNonNull(intersectNodeId, "intersectNodeId");
    }

    @Override
    public String render() {
      return "Intersect(" + intersectNodeId.uniqueName() + ")";
    }
  }

  /** The build side's node IDs may semi-mask the probe-side scan of this node. */
  record SemiMaskCandidate(PropertyExpression nodeId) implements PhysicalAlternative {

    public SemiMaskCandidate {
      Objects.requireNonNull(nodeId, "nodeId");
    }

    @Override
    public String render() {
      return "SemiMask(" + nodeId.uniqueName() + ")";
    }
  }

  /**
   * A keyless count consumed only by {@code > 0}: an existence check that may stop at the first
   * qualifying row.
   */
  record ExistenceCandidate() implements PhysicalAlternative {
    @Override
    public String render() {
      return "Existence";
    }
  }

  /**
   * An extension whose neighbour and relationship nothing above reads, below an aggregate: it may
   * read each bound node's degree from list lengths and carry it as the batch multiplicity instead
   * of decoding the neighbours.
   */
  record DegreeCountCandidate() implements PhysicalAlternative {
    @Override
    public String render() {
      return "DegreeCount";
    }
  }

  /**
   * An extension whose neighbour and relationship nothing above reads, below an aggregate whose
   * every aggregate counts rows: it keeps its bound group unflat and writes each bound node's
   * degree into {@code degree}, an {@code INT64} expression of the bound group, dropping the bound
   * nodes without neighbours; the aggregate above sums the degrees instead of counting rows.
   */
  record DegreeColumnCandidate(BoundExpression degree) implements PhysicalAlternative {
    public DegreeColumnCandidate {
      Objects.requireNonNull(degree, "degree");
    }

    @Override
    public String render() {
      return "DegreeColumn(" + degree.uniqueName() + ")";
    }
  }

  /**
   * An extension that reaches at most one neighbour per bound node: it keeps its bound group unflat
   * and writes the neighbour's internal ID and the relationship's properties into the bound group,
   * dropping the bound nodes without a neighbour, instead of flattening the bound group and opening
   * a neighbour group.
   */
  record ToOneCandidate() implements PhysicalAlternative {
    @Override
    public String render() {
      return "ToOne";
    }
  }

  /** A keyless count of rows or internal IDs over an unfiltered pattern: a direct count. */
  record DirectCountCandidate() implements PhysicalAlternative {
    @Override
    public String render() {
      return "DirectCount";
    }
  }
}
