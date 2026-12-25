package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LookupJoinEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.PlanCostModel;

/**
 * The cost model {@link JoinOrderStep} enumerates and chooses with: retention, the hash-join cost
 * gate and the lookup-join candidate read the same costs. Native's formulas ({@link
 * NativeCostModel}) by default; batches and bytes ({@link BatchByteCostModel}) with the opt-in rule
 * {@code BatchAndByteJoinCost}; native's formulas with semi-masked probe pipelines at their masked
 * share ({@link SemiMaskedNativeCostModel}) with the opt-in rule {@code SemiMaskedJoinCost}.
 */
sealed interface JoinOrderCostModel extends PlanCostModel, LookupJoinEstimates
    permits NativeCostModel, BatchByteCostModel, SemiMaskedNativeCostModel {}
