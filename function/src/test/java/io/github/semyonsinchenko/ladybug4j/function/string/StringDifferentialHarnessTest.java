package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

class StringDifferentialHarnessTest {
  private static final long SEED = 0x08_5EED_CAFE_BABEL;

  @Test
  void seededScalarVectorPlainAndDictionaryPathsAgree() {
    Random random = new Random(SEED);
    List<byte[]> values = corpus(random);
    boolean[] nulls = new boolean[values.size()];
    for (int row = 11; row < nulls.length; row += 17) nulls[row] = true;
    byte[] needle = "aaaaab".getBytes(StandardCharsets.UTF_8);

    try (Harness fixture = new Harness(values, nulls);
        SelectionVector selection =
            SelectionVector.indexed(
                selectedRows(values.size()), values.size(), fixture.governor, fixture.scope)) {
      ValueVector plain = fixture.projectionOutput();
      fixture.chunk.setSelection(selection);
      StringMorselKernels.project(
          new StringMorselKernels.Context(
              new Utf8Constant("aaaaab"),
              StringKernelPolicy.Operation.CONTAINS,
              StringKernelPolicy.scalarEverywhere(),
              StringKernelPolicy.currentMachineFacts(),
              new StringKernelMetrics()),
          fixture.input,
          selection,
          StringEncodingFact.UNKNOWN,
          plain);

      // Results stay in the input row domain: selected row r is output row r.
      assertEquals(values.size(), plain.count());
      for (int row : selectedRows(values.size())) {
        assertEquals(nulls[row], plain.isNull(row), failure("plain validity", row));
        if (!nulls[row]) {
          assertEquals(
              scalarContains(values.get(row), needle),
              plain.getBoolean(row),
              failure("plain value", row));
        }
      }
      assertEquals(0, fixture.governor.metrics().snapshot().compactions(), "kernels never compact");

      ValueVector dictionary = fixture.output(values.size());
      DictionaryStringFilter.evaluate(
          fixture.entries,
          fixture.dictionaryIndexes,
          view ->
              scalarContains(view.bytes().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE), needle),
          dictionary,
          new StringKernelMetrics());
      for (int row = 0; row < values.size(); row++) {
        assertEquals(nulls[row], dictionary.isNull(row), failure("dictionary validity", row));
        if (!nulls[row]) {
          assertEquals(
              scalarContains(values.get(row), needle),
              dictionary.getBoolean(row),
              failure("dictionary value", row));
        }
      }

      for (int trial = 0; trial < 300; trial++) {
        byte[] left = ascii(random, random.nextInt(193));
        byte[] right = ascii(random, random.nextInt(33));
        int leftPad = 1 + random.nextInt(7);
        int rightPad = 1 + random.nextInt(7);
        byte[] leftBacking = new byte[left.length + leftPad + 3];
        byte[] rightBacking = new byte[right.length + rightPad + 3];
        System.arraycopy(left, 0, leftBacking, leftPad, left.length);
        System.arraycopy(right, 0, rightBacking, rightPad, right.length);
        MemorySegment leftSegment = MemorySegment.ofArray(leftBacking);
        MemorySegment rightSegment = MemorySegment.ofArray(rightBacking);
        assertEquals(
            StringKernels.equals(
                leftSegment, leftPad, left.length, rightSegment, rightPad, right.length, null),
            AsciiVectorKernels.equals(
                leftSegment, leftPad, left.length, rightSegment, rightPad, right.length, null),
            failure("vector equals", trial));
        assertEquals(
            StringKernels.contains(
                leftSegment, leftPad, left.length, rightSegment, rightPad, right.length, null),
            AsciiVectorKernels.contains(
                leftSegment, leftPad, left.length, rightSegment, rightPad, right.length, null),
            failure("vector contains", trial));
      }
      dictionary.close();
    }
  }

  private static List<byte[]> corpus(Random random) {
    List<byte[]> values = new ArrayList<>();
    for (String value :
        List.of(
            "",
            "ascii",
            "café",
            "漢字",
            "🙂",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab",
            "a".repeat(400),
            "éa",
            "aé",
            "prefix-prefix-prefix-z")) {
      values.add(value.getBytes(StandardCharsets.UTF_8));
    }
    values.add(new byte[] {(byte) 0xff, 'a', 'b'});
    for (int row = values.size(); row < 160; row++) {
      if (row % 9 == 0) {
        values.add(
            ("x".repeat(row % 31) + "🙂" + "y".repeat(row % 23)).getBytes(StandardCharsets.UTF_8));
      } else if (row % 7 == 0) {
        values.add("aaaaaaaaaaaaaaaaaaaaaaaaaaaaab".getBytes(StandardCharsets.UTF_8));
      } else {
        values.add(ascii(random, random.nextInt(180)));
      }
    }
    return values;
  }

  private static byte[] ascii(Random random, int length) {
    byte[] value = new byte[length];
    for (int i = 0; i < value.length; i++) value[i] = (byte) ('a' + random.nextInt(5));
    return value;
  }

  private static int[] selectedRows(int count) {
    int[] selected = new int[count - count / 4];
    int next = 0;
    for (int row = 0; row < count; row++) if (row % 4 != 3) selected[next++] = row;
    return selected;
  }

  private static boolean scalarContains(byte[] haystack, byte[] needle) {
    return StringKernels.contains(
        MemorySegment.ofArray(haystack),
        0,
        haystack.length,
        MemorySegment.ofArray(needle),
        0,
        needle.length,
        null);
  }

  private static String failure(String operation, int item) {
    return operation + " seed=" + Long.toUnsignedString(SEED) + " item=" + item;
  }

  private static final class Harness implements AutoCloseable {
    final RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    final MemoryScope scope = MemoryScope.create("string-differential", ScopeRole.QUERY);
    final MemoryGovernor governor = new MemoryGovernor(1 << 24, new MemoryMetrics());
    final DataChunk chunk;
    final ValueVector input;
    final MemoryOwner dictionaryOwner;
    final BufferLease dictionaryAuthority;
    final DictionaryStringFilter.Entries entries;
    final int[] dictionaryIndexes;
    private final long[] offsets;
    private final int[] lengths;
    private final boolean[] dictionaryNulls;

    Harness(List<byte[]> values, boolean[] nulls) {
      chunk = DataChunk.create(values.size(), governor, scope);
      input =
          ValueVector.allocate(
              VectorLayout.utf8(true), values.size(), chunk.state(), governor, scope);
      chunk.setVector(0, input);
      for (int row = 0; row < values.size(); row++) {
        byte[] value = values.get(row);
        input.appendUtf8(row, value);
        if (nulls[row]) input.setNull(row);
      }
      input.setBaseAndCount(0, values.size());

      Map<Bytes, Integer> distinct = new LinkedHashMap<>();
      dictionaryIndexes = new int[values.size()];
      for (int row = 0; row < values.size(); row++) {
        Bytes key = nulls[row] ? null : new Bytes(values.get(row));
        dictionaryIndexes[row] = distinct.computeIfAbsent(key, ignored -> distinct.size());
      }
      offsets = new long[distinct.size()];
      lengths = new int[distinct.size()];
      dictionaryNulls = new boolean[distinct.size()];
      long size = 0;
      for (Map.Entry<Bytes, Integer> entry : distinct.entrySet()) {
        int index = entry.getValue();
        offsets[index] = size;
        dictionaryNulls[index] = entry.getKey() == null;
        if (entry.getKey() != null) {
          lengths[index] = entry.getKey().bytes.length;
          size += lengths[index];
        }
      }
      dictionaryOwner = MemoryOwner.allocate(allocator, size, MemoryPurpose.DATA, governor, scope);
      dictionaryAuthority = dictionaryOwner.lease();
      for (Map.Entry<Bytes, Integer> entry : distinct.entrySet()) {
        if (entry.getKey() != null) {
          MemorySegment.copy(
              MemorySegment.ofArray(entry.getKey().bytes),
              0,
              dictionaryAuthority.segment(),
              offsets[entry.getValue()],
              lengths[entry.getValue()]);
        }
      }
      entries =
          new DictionaryStringFilter.Entries() {
            public int entryCount() {
              return offsets.length;
            }

            public long generation() {
              return 0;
            }

            public boolean isNull(int entryIndex) {
              return dictionaryNulls[entryIndex];
            }

            public ByteStringView openEntry(int entryIndex) {
              return ByteStringView.retain(
                  dictionaryAuthority,
                  offsets[entryIndex],
                  lengths[entryIndex],
                  StringEncodingFact.UNKNOWN);
            }

            public boolean readableForWholeEvaluation() {
              return true;
            }
          };
    }

    ValueVector output(int capacity) {
      ValueVector output =
          ValueVector.allocate(
              VectorLayout.booleanLayout(true),
              capacity,
              DataChunkState.create(capacity, governor, scope),
              governor,
              scope);
      return output;
    }

    /** A Boolean output column of the input's chunk, so it shares the input's selection. */
    ValueVector projectionOutput() {
      ValueVector output =
          ValueVector.allocate(
              VectorLayout.booleanLayout(true), input.capacity(), chunk.state(), governor, scope);
      chunk.setVector(chunk.vectorSlots(), output);
      return output;
    }

    @Override
    public void close() {
      dictionaryAuthority.close();
      dictionaryOwner.close();
      chunk.close();
      scope.close();
      allocator.close();
    }
  }

  @Test
  void seededIntegratedVectorDispatchMatchesScalarValuesValidityAndMetrics() {
    Random random = new Random(SEED);
    for (int trial = 0; trial < 40; trial++) {
      int rows = 1 + random.nextInt(24);
      List<byte[]> values = new ArrayList<>();
      boolean[] nulls = new boolean[rows];
      for (int row = 0; row < rows; row++) {
        values.add(ascii(random, random.nextInt(96)));
        nulls[row] = row % 7 == 3;
      }
      try (Harness fixture = new Harness(values, nulls)) {
        ValueVector output = fixture.projectionOutput();
        fixture.chunk.selectAll(rows);
        StringKernelMetrics metrics = new StringKernelMetrics();
        StringKernelPolicy policy =
            StringKernelPolicy.measuredForTests(
                StringKernelPolicy.currentMachineFacts(),
                StringKernelPolicyTest.vectorRow(StringKernelPolicy.Operation.CONTAINS));
        StringMorselKernels.Context context =
            new StringMorselKernels.Context(
                new Utf8Constant("ab"),
                StringKernelPolicy.Operation.CONTAINS,
                policy,
                StringKernelPolicy.currentMachineFacts(),
                metrics);
        // The generator writes only ASCII, so the producer declares the batch ASCII.
        StringMorselKernels.project(
            context,
            fixture.input,
            fixture.chunk.state().selection(),
            StringEncodingFact.ASCII,
            output);
        byte[] needle = "ab".getBytes(StandardCharsets.UTF_8);
        for (int row = 0; row < rows; row++) {
          assertEquals(
              nulls[row], output.isNull(row), failure("integrated validity", trial * 1000 + row));
          if (!nulls[row])
            assertEquals(
                scalarContains(values.get(row), needle),
                output.getBoolean(row),
                failure("integrated vector", trial * 1000 + row));
        }
        assertEquals(
            rows - java.util.stream.IntStream.range(0, rows).filter(i -> nulls[i]).count(),
            metrics.snapshot().vectorRows());

        // The vector filter keeps exactly the true, non-null rows, in the same row domain.
        StringMorselKernels.filter(context, fixture.input, fixture.chunk, StringEncodingFact.ASCII);
        SelectionVector survivors = fixture.chunk.state().selection();
        int survivor = 0;
        for (int row = 0; row < rows; row++) {
          if (!nulls[row] && scalarContains(values.get(row), needle)) {
            assertEquals(
                row, survivors.positionAt(survivor++), failure("filter", trial * 1000 + row));
          }
        }
        assertEquals(survivor, survivors.selectedCount());
        assertEquals(0, fixture.governor.metrics().snapshot().compactions());
      }
    }
  }

  private static final class Bytes {
    final byte[] bytes;

    Bytes(byte[] bytes) {
      this.bytes = bytes;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Bytes that && Arrays.equals(bytes, that.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }
}
