package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * Every per-type dispatch of the row-format consolidation is pinned by file and method (hash-table
 * scenario "New site fails the build"): a {@code switch} over {@link
 * io.github.semyonsinchenko.ladybug4j.function.row.ValueForm} or {@link
 * io.github.semyonsinchenko.ladybug4j.function.row.KeyType} anywhere in main sources, and, in the
 * touched files, a {@code switch} over {@code PhysicalTypeId}, {@code VectorLayout.Form} or an
 * {@code int} byte width. An unlisted site and a listed site that no longer exists both fail. The
 * nested-value sites are deliberate: one structural owner, {@code function.row.NestedValues},
 * dispatches once per schema node and batch, and is the only row-format file besides {@code
 * ValueForm.of} that switches over a vector layout form.
 */
class PerTypeDispatchSitesTest {

  private static final String VALUE_FORM =
      "io.github.semyonsinchenko.ladybug4j.function.row.ValueForm";
  private static final String KEY_TYPE = "io.github.semyonsinchenko.ladybug4j.function.row.KeyType";
  private static final String PHYSICAL_TYPE_ID =
      "io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId";
  private static final String LAYOUT_FORM =
      "io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form";
  private static final String INT = "int";

  private static final String PROCESSOR =
      "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/";
  private static final String FUNCTION =
      "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/";

  /** The touched files besides every file of {@code function.row}. */
  private static final Set<String> TOUCHED =
      Set.of(
          PROCESSOR + "join/HashTable.java",
          PROCESSOR + "result/RowBuffer.java",
          PROCESSOR + "sort/OrderKeys.java",
          PROCESSOR + "sort/SortRun.java",
          PROCESSOR + "sort/RunSort.java",
          PROCESSOR + "sort/OrderBySink.java",
          PROCESSOR + "sort/OrderByScan.java",
          PROCESSOR + "scan/TableColumnGather.java",
          PROCESSOR + "aggregate/HashAggregateScan.java",
          PROCESSOR + "aggregate/AggregateMerge.java",
          PROCESSOR + "aggregate/AggregateWorker.java",
          PROCESSOR + "join/HashJoinBuild.java",
          PROCESSOR + "join/HashJoinProbe.java",
          PROCESSOR + "result/ResultBatch.java",
          PROCESSOR + "scan/QueryPrimaryKeyLookup.java",
          FUNCTION + "aggregate/AggregateFunction.java",
          FUNCTION + "hash/VectorHashFunctions.java",
          FUNCTION + "hash/VectorKeyEquality.java");

  /** The inspected sites, as {@code path:method [selector]} with an occurrence suffix. */
  private static final List<String> PINNED =
      List.of(
          // Emitted or chosen once per stage class or per failure, never per row.
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/AggregateUpdateEmitter.java:definitionType"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/AggregateUpdateEmitter.java:of"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/AggregateUpdateEmitter.java:signed"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/AggregateUpdateEmitter.java:widened"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/AggregateUpdateIR.java:unsupported"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/OperatorCompilation.java:overflow"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/OperatorStageEmitter.java:keyHash"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:normalizedWord"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:nullKey"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:nullKey"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]#2",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:nullWord"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:prefilter"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:prefilterWord"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:valueKey"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKEmitter.java:valueKey"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]#2",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKIR.java:unsupported"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKIR.java:wordForm"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/VerifyingTopKStage.java:encode"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:addValue"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:extended"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerAll"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerBatchExtreme"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerEach"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerEachInArea"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerStored"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offersByArea"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:sumAll"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:sumEachInArea"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:unsignedSum"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:valueType"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:valueWidth"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:write"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/CollectLists.java:elementWidth"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/VectorHashFunctions.java:hash"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/VectorKeyEquality.java:equalsAt"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:append"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:copyRange"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:encodeFloatingOrderKeys"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:encodeOrderKeys"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:fixedWidth"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:gather"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:keepOrderKeysAtMost"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:longAt"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/KeyHashing.java:hashAt"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/KeyHashing.java:hashInto"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/KeyShape.java:logicalOfPhysical"
              + " [io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/KeyType.java:ofOrNull"
              + " [io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:appendPlaceholders"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:canonicalizeIntervalNode"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:compareLeaves"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:copyNode"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:equalLeaves"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:expandPairs"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:expandRange"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:foldPairs"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/NestedValues.java:hashNode"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/ValueForm.java:fixed"
              + " [int]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/ValueForm.java:nested"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/ValueForm.java:of"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/aggregate/AggregateMerge.java:applyDistinct"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/join/HashTable.java:keysEqual"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/join/HashTable.java:loadProbeWords"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/join/HashTable.java:probeKeyEquals"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/join/HashTable.java:storedKeyEquals"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/join/HashTable.java:wordsOf"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/join/KeyDomainHandles.java:of"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/sort/OrderKeys.java:encode"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/sort/OrderKeys.java:firstKeyPrefilters"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/sort/OrderKeys.java:formOf"
              + " [int]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/sort/OrderKeys.java:orderKeyBytes"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/scan/QueryPrimaryKeyLookup.java:copy"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/ResultBatch.java:publishColumn"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:addSpillFields"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:allocateFirstGroup"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:append"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:appendRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:chunkBufferBytes"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:copyRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:copyRowsUnrecorded"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:describe"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:ensureRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:getFixed"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/result/RowBuffer.java:restore"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          // Once per relationship column of a to-one scan, at setup and per bound batch.
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/scan/ToOneColumns.java:scatterColumn"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/scan/ToOneColumns.java:writableForm"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/scan/TableColumnGather.java:copyValue"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/scan/TableColumnGather.java:writeFixed"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]");

  /**
   * The structural owner of nested values: within the row-format files, the only dispatch over a
   * vector layout form besides {@code ValueForm.of} lives in {@code NestedValues}, so no operator
   * or row owner grows a second nested traversal or copy loop.
   */
  private static final String NESTED_OWNER = FUNCTION + "row/NestedValues.java:";

  @Test
  void everyDispatchSiteIsPinned() throws IOException {
    assertEquals(sorted(PINNED), sites(scan().sites()));
  }

  @Test
  void onlyTheStructuralOwnerDispatchesOverNestedLayouts() throws IOException {
    for (String site : sites(scan().sites())) {
      if (site.endsWith("[" + LAYOUT_FORM + "]")
          && !site.startsWith(FUNCTION + "row/ValueForm.java:of ")) {
        assertTrue(
            site.startsWith(NESTED_OWNER), "layout-form dispatch outside NestedValues: " + site);
      }
    }
  }

  /**
   * The only row-format dispatches allowed inside a loop body, each in a loop over plan- or
   * schema-sized items, never over rows, values, or pairs: the hash-chain key comparison walks the
   * key columns of one candidate entry; the directory's key words load once per key column and
   * call, each in its own per-row loop below the switch; the row buffer and the DISTINCT merge
   * dispatch once per column or per chunk; the structural owner dispatches once per schema node and
   * batch. A switch placed in any other loop, such as a per-row or per-pair batch loop, fails this
   * test.
   */
  private static final List<String> LOOP_ALLOWED =
      List.of(
          // A loop over the aggregates of a schema, not over rows.
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/AggregateUpdateIR.java:unsupported"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/TopKIR.java:unsupported"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          FUNCTION
              + "row/NestedValues.java:appendPlaceholders"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          FUNCTION
              + "row/NestedValues.java:expandRange"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          PROCESSOR
              + "aggregate/AggregateMerge.java:applyDistinct"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "join/HashTable.java:keysEqual"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          PROCESSOR
              + "join/HashTable.java:loadProbeWords"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          PROCESSOR
              + "result/RowBuffer.java:addSpillFields"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:allocateFirstGroup"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:append"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:appendRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:chunkBufferBytes"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:copyRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:copyRowsUnrecorded"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:describe"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:ensureRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          PROCESSOR
              + "result/RowBuffer.java:restore"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]");

  @Test
  void noRowFormatDispatchRunsInsideABatchLoop() throws IOException {
    List<SwitchScanner.Site> inLoops = new ArrayList<>();
    for (SwitchScanner.Site site : scan().sites()) {
      if (site.inLoop()) {
        inLoops.add(site);
      }
    }
    assertEquals(sorted(LOOP_ALLOWED), sites(inLoops), "type switches inside loop bodies");
  }

  /** The loop gate sees a switch planted in a per-row loop, and not one hoisted before it. */
  @Test
  void theLoopGateCatchesAPlantedPerRowSwitch() throws IOException {
    String planted =
        """
        class Planted {
          enum Form { A, B }
          int perRow(Form form, int[] rows) {
            int sum = 0;
            for (int row : rows) {
              switch (form) {
                case A -> sum += row;
                case B -> sum -= row;
              }
            }
            return sum;
          }
          int hoisted(Form form, int[] rows) {
            int sign = switch (form) { case A -> 1; case B -> -1; };
            int sum = 0;
            int i = 0;
            while (i < rows.length) {
              sum += sign * rows[i++];
            }
            return sum;
          }
          Runnable lambdaInLoop(Form form) {
            Runnable last = null;
            for (int i = 0; i < 2; i++) {
              last = () -> { switch (form) { case A, B -> {} } };
            }
            return last;
          }
        }
        """;
    JavaFileObject source =
        new SimpleJavaFileObject(URI.create("string:///Planted.java"), JavaFileObject.Kind.SOURCE) {
          @Override
          public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return planted;
          }
        };
    List<String> sites = new ArrayList<>();
    try (StandardJavaFileManager fileManager =
        ToolProvider.getSystemJavaCompiler()
            .getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
      for (SwitchScanner.Site site :
          SwitchScanner.scan(
                  List.of(source), System.getProperty("java.class.path"), fileManager, s -> "P")
              .sites()) {
        sites.add(site.member() + " " + site.inLoop());
      }
    }
    // A lambda body is its own scope: the loop around its creation is not a loop over its rows.
    assertEquals(List.of("perRow true", "hoisted false", "lambdaInLoop false"), sites);
  }

  private static SwitchScanner.Report scan() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by main/build.gradle.kts");
    Path rootDir = Path.of(System.getProperty("ladybug4j.rootDir", ".")).toAbsolutePath();
    List<File> files = new ArrayList<>();
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      try (Stream<Path> walk = Files.walk(dir)) {
        walk.filter(path -> path.toString().endsWith(".java") && !path.endsWith("module-info.java"))
            .sorted()
            .forEach(path -> files.add(path.toFile()));
      }
    }
    SwitchScanner.Report report;
    try (StandardJavaFileManager fileManager =
        ToolProvider.getSystemJavaCompiler()
            .getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
      List<JavaFileObject> sources = new ArrayList<>();
      fileManager.getJavaFileObjectsFromFiles(files).forEach(sources::add);
      report =
          SwitchScanner.scan(
              sources,
              System.getProperty("java.class.path"),
              fileManager,
              source -> rootDir.relativize(Path.of(source.toUri())).toString());
    }
    return report;
  }

  /**
   * Whether a switch is a row-format dispatch: over {@code ValueForm} or {@code KeyType} anywhere,
   * or over a physical type, a layout form or an {@code int} width in a touched file.
   */
  private static boolean inspected(SwitchScanner.Site site) {
    boolean rowType =
        site.selectorType().equals(VALUE_FORM) || site.selectorType().equals(KEY_TYPE);
    boolean touched = TOUCHED.contains(site.source()) || site.source().contains("/function/row/");
    boolean rowFormat =
        site.selectorType().equals(PHYSICAL_TYPE_ID)
            || site.selectorType().equals(LAYOUT_FORM)
            || site.selectorType().equals(INT);
    return rowType || (touched && rowFormat);
  }

  private static List<String> sites(List<SwitchScanner.Site> sites) {
    List<String> inspected = new ArrayList<>();
    for (SwitchScanner.Site site : sites) {
      if (inspected(site)) {
        inspected.add(site.source() + ":" + site.member() + " [" + site.selectorType() + "]");
      }
    }
    // A method may hold more than one dispatch over the same type; number them in source order.
    Map<String, Integer> occurrences = new LinkedHashMap<>();
    TreeSet<String> unique = new TreeSet<>();
    for (String site : inspected) {
      int occurrence = occurrences.merge(site, 1, Integer::sum);
      unique.add(occurrence == 1 ? site : site + "#" + occurrence);
    }
    return List.copyOf(unique);
  }

  private static List<String> sorted(List<String> sites) {
    return sites.stream().sorted().toList();
  }
}
