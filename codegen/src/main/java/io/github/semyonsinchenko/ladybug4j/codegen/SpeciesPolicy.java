package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import jdk.incubator.vector.IntVector;

/**
 * The explicit vector species every generated block uses: one species per lane width ({@code
 * LongVector}, {@code IntVector}, {@code ByteVector}) at one bit size, or none when the bit size is
 * below 128. Computed once per backend from {@code IntVector.SPECIES_PREFERRED} and the stage-08
 * machine facts; tests construct explicit policies so classification and rendering do not depend on
 * the build machine. The policy is rendered into the explain report and is part of the cache key.
 *
 * <p>Boolean and validity nodes run on 64-row {@code long} words and need no species.
 *
 * <p>Lifetime: immutable ({@code IMMUTABLE_PLAN}).
 *
 * @param vectorBits the species bit size: 128, 256, or 512, or 0 for no vector support
 * @param machine the normalized CPU and OS of the measurement, part of the cache key
 */
record SpeciesPolicy(int vectorBits, String machine) {

  public SpeciesPolicy {
    if (vectorBits != 0 && vectorBits != 128 && vectorBits != 256 && vectorBits != 512) {
      throw new IllegalArgumentException("unsupported species bit size " + vectorBits);
    }
    if (machine == null || machine.isBlank()) {
      throw new IllegalArgumentException("machine");
    }
  }

  /** The policy of the running JVM: the preferred species, or none below 128 bits. */
  public static SpeciesPolicy current() {
    int bits = IntVector.SPECIES_PREFERRED.vectorBitSize();
    StringKernelPolicy.MachineFacts facts = StringKernelPolicy.currentMachineFacts();
    return new SpeciesPolicy(bits < 128 ? 0 : Math.min(bits, 512), facts.cpu());
  }

  /** An explicit policy for tests and measurements. */
  static SpeciesPolicy of(int vectorBits) {
    return new SpeciesPolicy(vectorBits, "explicit");
  }

  /** Whether lanes of {@code type} have a species: 64- and 32-bit integers and internal IDs. */
  public boolean supports(PhysicalTypeId type) {
    return vectorBits != 0
        && (type == PhysicalTypeId.INT64
            || type == PhysicalTypeId.INT32
            || type == PhysicalTypeId.INTERNAL_ID);
  }

  /** The Java expression of the species for lanes of {@code type}; requires {@link #supports}. */
  String speciesExpression(PhysicalTypeId type) {
    if (!supports(type)) {
      throw new IllegalArgumentException("no species for " + type + " under " + this);
    }
    return (type == PhysicalTypeId.INT32 ? "IntVector" : "LongVector") + ".SPECIES_" + vectorBits;
  }

  /** The vector class of lanes of {@code type}. */
  static String vectorClass(PhysicalTypeId type) {
    return type == PhysicalTypeId.INT32 ? "IntVector" : "LongVector";
  }

  /** The deterministic rendering used by explain and the cache key. */
  public String render() {
    if (vectorBits == 0) {
      return "species none (" + machine + ")";
    }
    return "species "
        + vectorBits
        + "-bit LongVector/IntVector/ByteVector.SPECIES_"
        + vectorBits
        + " ("
        + machine
        + ")";
  }
}
