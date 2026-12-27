package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.memory.*;
import io.github.semyonsinchenko.ladybug4j.common.memory.NativeAllocator;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.*;
import io.github.semyonsinchenko.ladybug4j.common.vector.*;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DictionaryStringFilterTest {
  @Test
  void dictionaryEvaluatesOnlyReferencedEntriesMapsNullsAndCountsActualAvoidance() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      int[] indexes = {0, 1, 0, 2, 1, 0};
      StringKernelMetrics metrics = new StringKernelMetrics();
      ValueVector output = fixture.output(indexes.length);
      DictionaryStringFilter.evaluate(
          fixture.entries(true), indexes, v -> v.length() == 1, output, metrics);
      assertOutput(
          output,
          new boolean[] {true, false, true, false, false, true},
          new boolean[] {true, true, true, false, true, true});
      assertEquals(3, metrics.snapshot().comparisonsAvoided());
      assertEquals(2, metrics.snapshot().rows());
      assertEquals(0, fixture.opened[3], "unused dictionary entry must not be opened");
      output.close();
    }
  }

  @Test
  void invalidIndexClearsPreviouslyPublishedDictionaryOutput() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      ValueVector output = fixture.output(2);
      output.setBaseAndCount(0, 2);
      assertThrows(
          IndexOutOfBoundsException.class,
          () ->
              DictionaryStringFilter.evaluate(
                  fixture.entries(true),
                  new int[] {0, 4},
                  value -> true,
                  output,
                  new StringKernelMetrics()));
      assertEquals(0, output.count());
      output.close();
    }
  }

  @Test
  void predicateFailurePublishesNoPartialDictionaryOutput() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      ValueVector output = fixture.output(3);
      assertThrows(
          IllegalStateException.class,
          () ->
              DictionaryStringFilter.evaluate(
                  fixture.entries(true),
                  new int[] {0, 1, 0},
                  value -> {
                    if (value.length() == 2) throw new IllegalStateException("predicate failure");
                    return true;
                  },
                  output,
                  new StringKernelMetrics()));
      assertEquals(0, output.count());
      output.close();
    }
  }

  @Test
  void unavailableDictionaryFallsBackPerRowWithIdenticalResults() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      int[] indexes = {0, 1, 0, 2, 1, 0};
      ValueVector cached = fixture.output(indexes.length);
      ValueVector fallback = fixture.output(indexes.length);
      DictionaryStringFilter.evaluate(
          fixture.entries(true), indexes, v -> v.length() == 1, cached, new StringKernelMetrics());
      StringKernelMetrics metrics = new StringKernelMetrics();
      DictionaryStringFilter.evaluate(
          fixture.entries(false), indexes, v -> v.length() == 1, fallback, metrics);
      for (int i = 0; i < indexes.length; i++) {
        assertEquals(cached.isNull(i), fallback.isNull(i));
        if (!cached.isNull(i)) assertEquals(cached.getBoolean(i), fallback.getBoolean(i));
      }
      assertEquals(1, metrics.snapshot().fallbacks());
      assertEquals(5, metrics.snapshot().rows());
      cached.close();
      fallback.close();
    }
  }

  @Test
  void nonzeroBaseDictionaryOutputIsRejectedWithoutResettingTheSlice() {
    try (DictionaryFixture fixture = new DictionaryFixture();
        ValueVector parent = fixture.output(2);
        ValueVector slice = parent.slice(1, 1)) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              DictionaryStringFilter.evaluate(
                  fixture.entries(true),
                  new int[] {0},
                  value -> true,
                  slice,
                  new StringKernelMetrics()));
      assertEquals(1, slice.base());
    }
  }

  @Test
  void identicalEvaluationsReportIdenticalCounters() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      int[] indexes = {0, 1, 0, 2, 1, 0};
      StringKernelMetrics one = new StringKernelMetrics();
      StringKernelMetrics two = new StringKernelMetrics();
      ValueVector first = fixture.output(indexes.length);
      ValueVector second = fixture.output(indexes.length);
      DictionaryStringFilter.evaluate(
          fixture.entries(true), indexes, v -> v.length() == 1, first, one);
      DictionaryStringFilter.evaluate(
          fixture.entries(true), indexes, v -> v.length() == 1, second, two);
      assertEquals(one.snapshot(), two.snapshot());
      first.close();
      second.close();
    }
  }

  /** The counters hold no vector or scalar path and no path decision. */
  @Test
  void countersNameNoStringPath() {
    for (java.lang.reflect.RecordComponent component :
        StringKernelMetrics.Snapshot.class.getRecordComponents()) {
      String name = component.getName().toLowerCase(java.util.Locale.ROOT);
      assertFalse(
          name.contains("vector") || name.contains("scalar") || name.contains("decision"), name);
    }
  }

  private static void assertOutput(ValueVector output, boolean[] values, boolean[] validity) {
    assertEquals(values.length, output.count());
    for (int i = 0; i < values.length; i++) {
      assertEquals(!validity[i], output.isNull(i), "validity row " + i);
      if (validity[i]) assertEquals(values[i], output.getBoolean(i), "value row " + i);
    }
  }

  private static final class DictionaryFixture implements AutoCloseable {
    final NativeAllocator allocator = new NativeAllocator();
    final MemoryScope scope = MemoryScope.create("dictionary", ScopeRole.QUERY);
    final MemoryGovernor governor = new MemoryGovernor(1 << 20, new MemoryMetrics());
    final MemoryOwner owner =
        MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
    final BufferLease authority = owner.lease();
    final long[] offsets = {0, 1, 3, 3};
    final int[] lengths = {1, 2, 0, 1};
    final int[] opened = new int[4];

    DictionaryFixture() {
      byte[] bytes = "abbz".getBytes(StandardCharsets.UTF_8);
      java.lang.foreign.MemorySegment.copy(
          java.lang.foreign.MemorySegment.ofArray(bytes), 0, authority.segment(), 0, bytes.length);
    }

    ValueVector output(int capacity) {
      DataChunkState state = DataChunkState.create(capacity, governor, scope);
      return ValueVector.allocate(
          VectorLayout.booleanLayout(true), capacity, state, governor, scope);
    }

    DictionaryStringFilter.Entries entries(boolean readable) {
      return new DictionaryStringFilter.Entries() {
        public int entryCount() {
          return 4;
        }

        public boolean isNull(int entry) {
          return entry == 2;
        }

        public ByteStringView openEntry(int entry) {
          opened[entry]++;
          if (entry == 3) throw new AssertionError("unused entry opened");
          return ByteStringView.retain(authority, offsets[entry], lengths[entry]);
        }

        public boolean readableForWholeEvaluation() {
          return readable;
        }
      };
    }

    public void close() {
      authority.close();
      owner.close();
      scope.close();
      allocator.close();
    }
  }
}
