package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.NativeAllocator;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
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
import org.junit.jupiter.api.Test;

class StringDifferentialHarnessTest {
  private static final long SEED = 0x08_5EED_CAFE_BABEL;

  /** The dictionary path agrees with the per-row byte oracle on values and validity. */
  @Test
  void seededDictionaryAndRowOracleAgree() {
    Random random = new Random(SEED);
    List<byte[]> values = corpus(random);
    boolean[] nulls = new boolean[values.size()];
    for (int row = 11; row < nulls.length; row += 17) nulls[row] = true;
    byte[] needle = "aaaaab".getBytes(StandardCharsets.UTF_8);

    try (Harness fixture = new Harness(values, nulls)) {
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
      assertEquals(0, fixture.governor.metrics().snapshot().compactions(), "no compaction");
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
    final NativeAllocator allocator = new NativeAllocator();
    final MemoryScope scope = MemoryScope.create("string-differential", ScopeRole.QUERY);
    final MemoryGovernor governor = new MemoryGovernor(1 << 24, new MemoryMetrics());
    final MemoryOwner dictionaryOwner;
    final BufferLease dictionaryAuthority;
    final DictionaryStringFilter.Entries entries;
    final int[] dictionaryIndexes;
    private final long[] offsets;
    private final int[] lengths;
    private final boolean[] dictionaryNulls;

    Harness(List<byte[]> values, boolean[] nulls) {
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
                  dictionaryAuthority, offsets[entryIndex], lengths[entryIndex]);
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

    @Override
    public void close() {
      dictionaryAuthority.close();
      dictionaryOwner.close();
      scope.close();
      allocator.close();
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
