package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A hand-written hot method stays within a bytecode budget. The scan reads the compiled classes of
 * a named list of hot classes (operators, storage decode, hash table, aggregate, sort and selection
 * loops) and their nest members with the JDK Class-File API, and fails for every method whose code
 * is longer than {@link #BUDGET_BYTES}. Constructors and class initializers are setup that runs
 * once per worker, query or class, never per batch, and are not checked. Generated code (the
 * interpreter kernels, {@code BlockUnpack}, fused stages) keeps its own budgets and is not listed.
 * Adding a hot class adds it to {@link #HOT_CLASSES}.
 */
class HotMethodSizeArchitectureTest {

  /**
   * The largest bytecode size of a hot method, in bytes of its {@code Code} attribute.
   *
   * <p>The facts behind the value: HotSpot never compiles a method above {@code HugeMethodLimit}
   * (8,000 bytes, {@code DontCompileHugeMethods}); one order-key method with ten loops and 2,500
   * bytes made {@code ts-group} 2.4x slower while its per-type split did not; a long single
   * invocation compiles OSR with its callees inlined, so a method with several hot loops gets one
   * large OSR version instead of small normal ones (58-94 KB OSR versions of a 390-byte root).
   * Split per-type loop methods measured neutral or faster run 80-450 bytes (the {@code
   * AggregateFunction} {@code *InArea} loops), and every single-loop hot method was at most 553
   * bytes when the budget was set; 1,000 bytes keeps them with headroom and is 2.5x below the
   * measured regression. {@code FreqInlineSize} (325) bounds what a caller inlines, not the size of
   * a loop method compiled on its own, so it is not the budget. The budget does not bound the
   * compiled size, which depends on inlining; the JIT guards ({@code HotLoopJitTest}) do that for
   * the watched loops.
   */
  static final int BUDGET_BYTES = 1_000;

  private static final String ROOT = "io.github.semyonsinchenko.ladybug4j.";

  /** Hot classes by binary name below {@link #ROOT}; nest members are scanned with their host. */
  static final List<String> HOT_CLASSES =
      List.of(
          "common.types.internal.Int128Math",
          "common.types.internal.IntervalMath",
          "common.vector.internal.Compaction",
          "common.vector.PackedChildSlices",
          "common.vector.PackedSliceWriter",
          "common.vector.SelectionCursor",
          "common.vector.SelectionVector",
          "common.vector.SelectionWriter",
          "common.vector.internal.Validity",
          "common.vector.VectorView",
          "function.aggregate.AggregateEntries",
          "function.aggregate.AggregateFunction",
          "function.hash.VectorHashFunctions",
          "function.hash.VectorKeyEquality",
          "function.kernel.VectorArithmetic",
          "function.row.BooleanValues",
          "function.row.FixedWidthValues",
          "function.row.InternalIdValues",
          "function.row.KeyEquality",
          "function.row.KeyHashing",
          "function.row.NestedValues",
          "function.row.RowValidity",
          "function.row.Utf8Values",
          "function.string.DictionaryStringFilter",
          "function.string.StringKernels",
          "function.string.TextToNumber",
          "function.string.ValueText",
          "function.scalar.FloatingText",
          "function.scalar.GammaMath",
          "graph.BidirectionalShortestSearch",
          "graph.TimeRespectingSearch",
          "main.CycleSampler",
          "processor.AdaptiveFilter",
          "processor.aggregate.AggregateMerge",
          "processor.aggregate.AggregateWorker",
          "processor.BandFilter",
          "processor.scan.ByteRangePredicate",
          "processor.recursive.CountAntiEdgeChain",
          "processor.recursive.CountChainRuntime",
          "processor.recursive.CountExtendChain",
          "processor.recursive.CountRelTable",
          "processor.join.CrossProduct",
          "processor.aggregate.Distinct",
          "processor.accumulate.FactorizedTable",
          "processor.accumulate.FactorizedTableScan",
          "processor.Filter",
          "processor.Flatten",
          "processor.aggregate.HashAggregateScan",
          "processor.join.HashJoinBuild",
          "processor.join.HashJoinProbe",
          "processor.join.HashTable",
          "processor.sort.IdListSort",
          "processor.join.Intersect",
          "processor.join.KeyDomainHandles",
          "processor.MeasuredStageTap",
          "processor.MultiplicityReducer",
          "processor.NodeLabelFilter",
          "processor.sort.OrderByScan",
          "processor.OperatorStageTap",
          "processor.sort.OrderBySink",
          "processor.sort.OrderKeys",
          "processor.sort.PartitionStrings",
          "processor.recursive.PathPropertyProbe",
          "processor.scan.PredicateEdgeStep",
          "processor.scan.PrimaryKeyScanNodeTable",
          "processor.Projection",
          "processor.result.ResultBatch",
          "processor.result.RowBuffer",
          "processor.sort.RunSort",
          "processor.scan.ScanNodeTable",
          "processor.scan.ScanPredicateFilter",
          "processor.scan.ScanRelTable",
          "processor.scan.SecondaryIndexScan",
          "processor.join.SemiMasker",
          "processor.aggregate.SimpleAggregate",
          "processor.aggregate.SimpleAggregateScan",
          "processor.sort.SortRun",
          "processor.scan.TableColumnGather",
          "processor.scan.ToOneColumns",
          "storage.ArtIndex",
          "storage.Codec",
          "storage.Codecs",
          "storage.Column",
          "storage.model.ColumnPredicate",
          "storage.model.ColumnPredicateSet",
          "storage.CsrGroup",
          "storage.DecodeScratch",
          "storage.DictionaryVerdicts",
          "storage.HashIndex",
          "storage.HyperLogLog",
          "storage.ListColumn",
          "storage.PageRangeReader",
          "storage.RebuiltHashIndex",
          "storage.RebuiltOrderedIndex",
          "storage.spi.RelTableScan",
          "storage.SemiMask",
          "storage.StructColumn",
          "storage.TemporalAdjacency",
          "storage.TemporalAdjacencyBuilder",
          "storage.TemporalAdjacencyWindow");

  @Test
  void everyHotMethodIsWithinTheBudget() throws IOException {
    List<String> violations = new ArrayList<>();
    List<String> scanned = new ArrayList<>();
    for (String name : HOT_CLASSES) {
      for (ClassModel model : withNestMembers(ROOT + name)) {
        violations.addAll(violations(model, BUDGET_BYTES));
        for (MethodModel method : model.methods()) {
          scanned.add(model.thisClass().asInternalName() + "." + method.methodName().stringValue());
        }
      }
    }
    // A nest member is scanned with its host, and the scan is not trivially small.
    assertTrue(
        scanned.contains(
            "io/github/semyonsinchenko/ladybug4j/processor/join/HashTable$WorkerPartitions.appendEntries"),
        "nest members of the hot classes are not scanned");
    assertTrue(
        scanned.size() > 2_000, "expected the ~2,600 hot methods, scanned " + scanned.size());
    assertEquals(List.of(), violations, "hot methods above " + BUDGET_BYTES + " bytecode bytes");
  }

  /** A planted method one byte above the budget fails; one at the budget and a constructor pass. */
  @Test
  void thePlantedCanaryIsCaught() {
    ClassModel planted = ClassFile.of().parse(plantedClass());
    assertEquals(
        List.of("Planted.oversized()V: " + (BUDGET_BYTES + 1) + " bytes > " + BUDGET_BYTES),
        violations(planted, BUDGET_BYTES));
  }

  /**
   * The methods of {@code model} whose code is longer than {@code budget}, as {@code
   * Owner.method(descriptor): N bytes > budget}; constructors and class initializers excluded.
   */
  static List<String> violations(ClassModel model, int budget) {
    String owner = model.thisClass().asInternalName();
    owner = owner.substring(owner.lastIndexOf('/') + 1);
    List<String> violations = new ArrayList<>();
    for (MethodModel method : model.methods()) {
      String name = method.methodName().stringValue();
      if (name.equals(ConstantDescs.INIT_NAME) || name.equals(ConstantDescs.CLASS_INIT_NAME)) {
        continue;
      }
      var code = method.findAttribute(Attributes.code());
      if (code.isEmpty()) {
        continue;
      }
      int length = code.get().codeLength();
      if (length > budget) {
        violations.add(
            owner
                + "."
                + name
                + method.methodType().stringValue()
                + ": "
                + length
                + " bytes > "
                + budget);
      }
    }
    return violations;
  }

  /** The class {@code binaryName} and every member of its nest, read from the test class path. */
  private static List<ClassModel> withNestMembers(String binaryName) throws IOException {
    ClassModel host = read(binaryName.replace('.', '/'));
    List<ClassModel> models = new ArrayList<>();
    models.add(host);
    var members = host.findAttribute(Attributes.nestMembers());
    if (members.isPresent()) {
      for (ClassEntry member : members.get().nestMembers()) {
        models.add(read(member.asInternalName()));
      }
    }
    return models;
  }

  private static ClassModel read(String internalName) throws IOException {
    try (InputStream in =
        HotMethodSizeArchitectureTest.class
            .getClassLoader()
            .getResourceAsStream(internalName + ".class")) {
      assertNotNull(in, "hot class not on the class path: " + internalName);
      return ClassFile.of().parse(in.readAllBytes());
    }
  }

  /**
   * A class with {@code oversized} ({@link #BUDGET_BYTES} {@code nop}s and a return, one byte above
   * the budget), {@code atBudget} (exactly the budget), and a constructor of twice the budget,
   * which the check skips.
   */
  private static byte[] plantedClass() {
    ClassDesc planted = ClassDesc.of("Planted");
    return ClassFile.of()
        .build(
            planted,
            type ->
                type.withMethodBody(
                        "oversized",
                        MethodTypeDesc.of(ConstantDescs.CD_void),
                        ClassFile.ACC_STATIC,
                        code -> {
                          for (int i = 0; i < BUDGET_BYTES; i++) {
                            code.nop();
                          }
                          code.return_();
                        })
                    .withMethodBody(
                        "atBudget",
                        MethodTypeDesc.of(ConstantDescs.CD_void),
                        ClassFile.ACC_STATIC,
                        code -> {
                          for (int i = 0; i < BUDGET_BYTES - 1; i++) {
                            code.nop();
                          }
                          code.return_();
                        })
                    .withMethodBody(
                        ConstantDescs.INIT_NAME,
                        ConstantDescs.MTD_void,
                        0,
                        code -> {
                          for (int i = 0; i < 2 * BUDGET_BYTES; i++) {
                            code.nop();
                          }
                          code.return_();
                        }));
  }
}
