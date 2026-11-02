package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.List;

/**
 * Prints the spike part of the remote session as JSON, so the session kit takes cells and their
 * applicable variants from the code instead of a second list. Groups:
 *
 * <ul>
 *   <li>{@code grid}: every {@link Grid#CELLS} cell with the variants that have a form for it,
 *       kernel form {@code CALL};
 *   <li>{@code sweep}: every {@link Grid#SWEEP_CELLS} cell in variants 1-3 ({@link
 *       Variant#ADAPTIVE} too on {@code mix} cells), the adaptivity sweeps of kill criterion K7;
 *   <li>{@code kernelForm}: cells for kill criterion K6 (checked arithmetic, decimal scaling,
 *       timestamp arithmetic), {@code INTERPRETER} and {@code FUSED}, forms {@code CALL} and {@code
 *       INLINE}, plus the {@code -XX:+PrintInlining} diagnostic run;
 *   <li>{@code superWord}: variant 5, {@code INTERPRETER} and {@code FUSED} under {@code
 *       -XX:-UseSuperWord};
 *   <li>{@code coldPath}: cells and backends for {@link CompileBenchmark} and {@link
 *       ColdPathRunner};
 *   <li>{@code calibration}: the fixed JMH benchmark of the noise rule (design D3 (a));
 *   <li>{@code repeats}: the three spike cells repeated late in the session (design D4 phase 7).
 * </ul>
 *
 * <p>Building every dataset once here also proves each cell name parses and builds.
 */
public final class GridPlan {
  static final List<String> KERNEL_FORM_CELLS =
      List.of(
          "arith:INT64:d4:s100:n0:all:cache:e0",
          "arith:INT64:d8:s100:n0:all:cache:e0",
          "arith:DEC64:d4:s100:n0:all:cache:e0",
          "arith:DEC64:d8:s100:n0:all:cache:e0",
          "arith:TIMESTAMP:d4:s100:n0:all:cache:e0",
          "filter:DEC64:d4:s10:n0:all:cache:e0");

  static final List<String> SUPERWORD_CELLS =
      List.of(
          "arith:INT64:d1:s100:n0:all:cache:e0",
          "arith:INT64:d4:s100:n0:all:cache:e0",
          "arith:DOUBLE:d4:s100:n0:all:cache:e0",
          "arith:TIMESTAMP:d4:s100:n0:all:cache:e0",
          "filter:INT64:d4:s10:n0:all:cache:e0",
          "conj:INT64:d3:s10:n0:all:cache:e0",
          "arith:INT64:d4:s100:n0:all:mem:e0");

  static final List<String> COLD_PATH_CELLS =
      List.of(
          "filter:INT64:d4:s10:n0:all:cache:e0",
          "filter:DOUBLE:d4:s10:n0:all:cache:e0",
          "arith:INT64:d16:s100:n0:all:cache:e0",
          "arith:TIMESTAMP:d8:s100:n0:all:cache:e0",
          "classA:DEC64:d0:s10:n0:all:cache:e0");

  static final String CALIBRATION_CELL = "arith:INT64:d4:s100:n0:all:cache:e0";

  static final List<String[]> REPEATS =
      List.of(
          new String[] {"arith:INT64:d4:s100:n0:all:cache:e0", "INTERPRETER,FUSED"},
          new String[] {"filter:DOUBLE:d4:s10:n0:all:cache:e0", "FUSED,FUSED_VECTOR"},
          new String[] {"classA:DEC64:d0:s10:n0:all:cache:e0", "INTERPRETER,FUSED"});

  private GridPlan() {}

  public static void main(String[] args) {
    StringBuilder json = new StringBuilder("{\n  \"grid\": [\n");
    List<String> entries = new ArrayList<>();
    try (Arena arena = Arena.ofShared()) {
      for (String cell : Grid.CELLS) {
        entries.add(entry(cell, variants(cell, arena, false)));
      }
      json.append(String.join(",\n", entries)).append("\n  ],\n");
      entries.clear();
      for (String cell : Grid.SWEEP_CELLS) {
        entries.add(entry(cell, sweepVariants(cell, arena)));
      }
      json.append("  \"sweep\": [\n").append(String.join(",\n", entries)).append("\n  ],\n");
      json.append("  \"kernelForm\": ").append(cells(KERNEL_FORM_CELLS, "INTERPRETER,FUSED"));
      json.append(",\n  \"superWord\": ").append(cells(SUPERWORD_CELLS, "INTERPRETER,FUSED"));
      entries.clear();
      for (String cell : COLD_PATH_CELLS) {
        entries.add(entry(cell, variants(cell, arena, true)));
      }
      json.append(",\n  \"coldPath\": [\n").append(String.join(",\n", entries)).append("\n  ]");
    }
    json.append(",\n  \"calibration\": {\"cell\": \"")
        .append(CALIBRATION_CELL)
        .append("\", \"variants\": \"INTERPRETER\"}");
    entries.clear();
    for (String[] repeat : REPEATS) {
      entries.add(entry(repeat[0], repeat[1]));
    }
    json.append(",\n  \"repeats\": [\n").append(String.join(",\n", entries)).append("\n  ]\n}");
    System.out.println(json);
  }

  /**
   * The variants measured on a grid or cold-path cell: those with a form for the stage, without the
   * adaptive chooser, and without vector blocks on INDEXED selections, where variant 3 runs variant
   * 2's scalar loop.
   */
  private static String variants(String cell, Arena arena, boolean compiledOnly) {
    Stage stage = Grid.build(cell, arena, 1L << 20, 0, 64).stage();
    boolean indexed = Grid.Cell.parse(cell).selection() == Selection.INDEXED;
    List<String> names = new ArrayList<>();
    for (Variant variant : Variant.values()) {
      if (variant.supports(stage)
          && variant != Variant.ADAPTIVE
          && !(indexed && variant == Variant.FUSED_VECTOR)
          && !(compiledOnly && variant == Variant.INTERPRETER)) {
        names.add(variant.name());
      }
    }
    return String.join(",", names);
  }

  private static String sweepVariants(String cell, Arena arena) {
    Stage stage = Grid.build(cell, arena, 1L << 20, 0, 64).stage();
    Grid.Cell parsed = Grid.Cell.parse(cell);
    List<String> names = new ArrayList<>(List.of("INTERPRETER", "FUSED"));
    if (Variant.FUSED_VECTOR.supports(stage) && parsed.selection() != Selection.INDEXED) {
      names.add("FUSED_VECTOR");
    }
    if (parsed.mixed() && Variant.ADAPTIVE.supports(stage)) {
      names.add("ADAPTIVE");
    }
    return String.join(",", names);
  }

  private static String cells(List<String> cells, String variants) {
    List<String> entries = new ArrayList<>();
    for (String cell : cells) {
      entries.add(entry(cell, variants));
    }
    return "[\n" + String.join(",\n", entries) + "\n  ]";
  }

  private static String entry(String cell, String variants) {
    return "    {\"cell\": \"" + cell + "\", \"variants\": \"" + variants + "\"}";
  }
}
