package io.github.semyonsinchenko.ladybug4j.processor.sort;

/**
 * The located physical contract of an order-by ({@link ProcessorContracts#ORDER_BY}): native {@code
 * OrderBy}, {@code OrderByMerge}, and {@code OrderByScan}, or {@code TopK} and {@code TopKScan}
 * ({@code src/processor/operator/order_by}). The mapper builds the package-private {@link
 * OrderBySink}, typed {@code ORDER_BY} or {@code TOP_K}, and its {@link OrderByScan}, typed {@code
 * ORDER_BY_SCAN} or {@code TOP_K_SCAN}; the merge is folded into the scan.
 *
 * <p>Lifetime: no instances.
 */
public final class OrderBy {

  private OrderBy() {}
}
