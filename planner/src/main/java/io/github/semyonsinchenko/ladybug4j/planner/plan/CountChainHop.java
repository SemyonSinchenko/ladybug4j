package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.planner.PlanBuilder;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.List;
import java.util.Objects;

/**
 * One hop of a count chain: native {@code CountChainRelScanSpec}. Relationship table {@code
 * relTableId} of group {@code relName} is read in {@code direction}, keyed by the hop's from-node
 * table: {@code FWD} when the from-node is the relationship's source side, {@code BWD} when it is
 * the destination side. Iterating {@code fromTableId} offsets and reading neighbours then yields
 * exactly the hop's (from, to) rows. A table pair occurs at most once in a relationship group, so a
 * hop reads one relationship table, where native keeps a list that always holds one entry.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record CountChainHop(
    long relTableId, String relName, ExtendDirection direction, long fromTableId, long toTableId) {

  public CountChainHop {
    Objects.requireNonNull(relName, "relName");
    Objects.requireNonNull(direction, "direction");
    if (direction == ExtendDirection.BOTH) {
      throw new PlannerInvariantException("a count chain hop reads one direction");
    }
  }

  /**
   * The hop from {@code from} to {@code to} over {@code rel}'s only group, read keyed by {@code
   * from}: {@code FWD} when {@code from} is the relationship's source. {@code null} when no table
   * of the group joins the two nodes' single tables in that orientation.
   */
  public static CountChainHop between(RelExpression rel, NodeExpression from, NodeExpression to) {
    long fromTable = singleTableId(from);
    long toTable = singleTableId(to);
    CatalogEntry group = nativeGroup(rel);
    if (fromTable < 0 || toTable < 0 || group == null) {
      return null;
    }
    boolean fromIsSource = rel.srcNodeName().equals(from.uniqueName());
    for (CatalogEntry.RelTableInfo info : infos(group)) {
      long infoFrom = fromIsSource ? info.srcTableId() : info.dstTableId();
      long infoTo = fromIsSource ? info.dstTableId() : info.srcTableId();
      if (infoFrom == fromTable && infoTo == toTable) {
        return new CountChainHop(
            info.relTableOid(),
            group.name(),
            fromIsSource ? ExtendDirection.FWD : ExtendDirection.BWD,
            fromTable,
            toTable);
      }
    }
    return null;
  }

  /**
   * The forward hop over the only table of {@code rel}'s only group, or {@code null} when the
   * relationship is not one natively stored group of exactly one table.
   */
  public static CountChainHop onlyTable(RelExpression rel) {
    CatalogEntry group = nativeGroup(rel);
    if (group == null || infos(group).size() != 1) {
      return null;
    }
    CatalogEntry.RelTableInfo info = infos(group).getFirst();
    return new CountChainHop(
        info.relTableOid(),
        group.name(),
        ExtendDirection.FWD,
        info.srcTableId(),
        info.dstTableId());
  }

  /**
   * Whether every table of {@code rel}'s groups stores {@code direction}, the direction a hop that
   * reads {@code rel} keyed by its from-node needs: a count-chain rewrite that orients a hop
   * against the stored direction would leave a plan the physical mapper must reject.
   */
  public static boolean stores(RelExpression rel, ExtendDirection direction) {
    return PlanBuilder.storageDirections(rel).contains(direction);
  }

  /**
   * The catalog ID of {@code rel}'s only group when it is stored natively (no scan function, no
   * external storage), or {@code -1}.
   */
  public static long nativeGroupId(RelExpression rel) {
    CatalogEntry group = nativeGroup(rel);
    return group == null ? -1 : group.oid().value();
  }

  /** The table ID of a single-table node, or {@code -1}. */
  public static long singleTableId(NodeExpression node) {
    return node.entries().size() == 1 ? node.entries().getFirst().oid().value() : -1;
  }

  /** The catalog name of a single-table node's table, or its rendering. */
  public static String tableName(NodeExpression node) {
    return node.entries().size() == 1 ? node.entries().getFirst().name() : node.render();
  }

  private static CatalogEntry nativeGroup(RelExpression rel) {
    if (rel.entries().size() != 1
        || !(rel.entries().getFirst().payload() instanceof CatalogEntry.RelGroupPayload group)
        || group.hasScanFunction()
        || (group.storage() != null && !group.storage().isEmpty())) {
      return null;
    }
    return rel.entries().getFirst();
  }

  private static List<CatalogEntry.RelTableInfo> infos(CatalogEntry group) {
    return ((CatalogEntry.RelGroupPayload) group.payload()).relTableInfos();
  }
}
