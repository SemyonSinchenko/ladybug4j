package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.memory.*;
import io.github.semyonsinchenko.ladybug4j.common.vector.*;
import java.nio.charset.StandardCharsets;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

class DictionaryAndPolicyTest {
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
      assertEquals(2, metrics.snapshot().scalarRows());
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
      assertEquals(5, metrics.snapshot().scalarRows());
      cached.close();
      fallback.close();
    }
  }

  @Test
  void unknownDictionaryFactIsConfirmedAndMemoizedPerOpenedEntry() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      ValueVector output = fixture.output(3);
      DictionaryStringFilter.evaluate(
          fixture.entries(true),
          new int[] {0, 0, 0},
          v -> v.confirmEncoding() == StringEncodingFact.ASCII,
          output,
          new StringKernelMetrics());
      assertEquals(1, fixture.opened[0]);
      assertTrue(output.getBoolean(0));
      output.close();
    }
  }

  @Test
  void publicByteViewConstructionCannotClaimAnEncodingFact() throws Exception {
    assertThrows(
        NoSuchMethodException.class,
        () ->
            ByteStringView.class.getMethod(
                "retain", BufferLease.class, long.class, int.class, StringEncodingFact.class));
    try (DictionaryFixture fixture = new DictionaryFixture();
        ByteStringView view = ByteStringView.retain(fixture.authority, 0, 1)) {
      assertEquals(StringEncodingFact.UNKNOWN, view.encodingFact());
    }
  }

  @Test
  void dictionaryEncodingFactsSurviveEvaluationsAndResetForANewGeneration() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      DictionaryStringFilter.Entries entries = fixture.entries(true);
      DictionaryStringFilter.EncodingFacts facts = new DictionaryStringFilter.EncodingFacts();
      ValueVector first = fixture.output(1);
      DictionaryStringFilter.evaluate(
          entries,
          new int[] {0},
          v -> v.encodingFact() == StringEncodingFact.ASCII,
          first,
          new StringKernelMetrics(),
          facts);
      assertTrue(first.getBoolean(0));
      first.close();

      fixture.authority.segment().set(java.lang.foreign.ValueLayout.JAVA_BYTE, 0, (byte) 0x80);
      ValueVector sameGeneration = fixture.output(1);
      DictionaryStringFilter.evaluate(
          entries,
          new int[] {0},
          v -> v.encodingFact() == StringEncodingFact.ASCII,
          sameGeneration,
          new StringKernelMetrics(),
          facts);
      assertTrue(sameGeneration.getBoolean(0), "same generation reuses the entry fact");
      sameGeneration.close();

      fixture.generation++;
      ValueVector nextGeneration = fixture.output(1);
      DictionaryStringFilter.evaluate(
          entries,
          new int[] {0},
          v -> v.encodingFact() == StringEncodingFact.VALID_UTF8_NON_ASCII,
          nextGeneration,
          new StringKernelMetrics(),
          facts);
      assertTrue(nextGeneration.getBoolean(0), "new generation confirms the replacement bytes");
      nextGeneration.close();
    }
  }

  @Test
  void dictionaryEncodingFactsUseEntryIdentityNotValueEquality() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      DictionaryStringFilter.Entries ascii = fixture.entries(true);
      DictionaryStringFilter.EncodingFacts facts = new DictionaryStringFilter.EncodingFacts();
      ValueVector first = fixture.output(1);
      DictionaryStringFilter.evaluate(
          ascii,
          new int[] {0},
          v -> v.encodingFact() == StringEncodingFact.ASCII,
          first,
          new StringKernelMetrics(),
          facts);
      assertTrue(first.getBoolean(0));
      first.close();

      fixture.authority.segment().set(java.lang.foreign.ValueLayout.JAVA_BYTE, 0, (byte) 0x80);
      DictionaryStringFilter.Entries equalByValue = entriesMatching(fixture, ascii);
      ValueVector second = fixture.output(1);
      DictionaryStringFilter.evaluate(
          equalByValue,
          new int[] {0},
          v -> v.encodingFact() == StringEncodingFact.VALID_UTF8_NON_ASCII,
          second,
          new StringKernelMetrics(),
          facts);
      assertTrue(second.getBoolean(0), "entry-set identity must reset facts");
      second.close();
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
  void policyIsDeterministicConservativeAndUnknownOrIndexedStaysScalar() {
    StringKernelPolicy policy = new StringKernelPolicy();
    StringKernelPolicy.MachineFacts baseline = StringKernelPolicy.BASELINE;
    StringKernelPolicy.Shape dense =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.EQUALS, 80, 3, SelectionForm.ALL, 100, 0);
    assertEquals(
        policy.decide(baseline, dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII),
        policy.decide(baseline, dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII));
    StringKernelPolicy.Decision unmeasured =
        policy.decide(baseline, dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.SCALAR, unmeasured.path());
    assertTrue(unmeasured.matrixRow().endsWith("-unmeasured"));
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        policy
            .decide(baseline, dense, StringEncodingFact.UNKNOWN, StringEncodingFact.ASCII)
            .path());
    StringKernelPolicy.Shape indexed =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.EQUALS, 80, 3, SelectionForm.INDEXED, 100, 0);
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        policy
            .decide(baseline, indexed, StringEncodingFact.ASCII, StringEncodingFact.ASCII)
            .path());
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        StringKernelPolicy.scalarEverywhere()
            .decide(baseline, dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII)
            .path());
  }

  @Test
  void policyMatchesMachineAndEveryShapeDimensionBeforeUsingMeasuredVectorRow() {
    StringKernelPolicy.MachineFacts machine = new StringKernelPolicy.MachineFacts("test", 25, 256);
    StringKernelPolicy.MatrixRow measured =
        new StringKernelPolicy.MatrixRow(
            StringKernelPolicy.Operation.CONTAINS,
            64,
            127,
            1,
            7,
            SelectionForm.BITMASK,
            50,
            80,
            10,
            20,
            12.5,
            10.0,
            StringKernelPolicy.Path.VECTOR,
            "measured-test-row",
            "test row");
    StringKernelPolicy policy = StringKernelPolicy.measuredForTests(machine, measured);
    StringKernelPolicy.Shape match =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.CONTAINS, 80, 3, SelectionForm.BITMASK, 60, 15);

    StringKernelPolicy.Decision decision =
        policy.decide(machine, match, StringEncodingFact.ASCII, StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.VECTOR, decision.path());
    assertEquals("measured-test-row", decision.matrixRow());
    assertTrue(decision.reason().contains("met the required margin"));

    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        policy
            .decide(
                new StringKernelPolicy.MachineFacts("other", 25, 256),
                match,
                StringEncodingFact.ASCII,
                StringEncodingFact.ASCII)
            .path());
    StringKernelPolicy.Shape wrongNullBucket =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.CONTAINS, 80, 3, SelectionForm.BITMASK, 60, 9);
    assertEquals(
        "none",
        policy
            .decide(machine, wrongNullBucket, StringEncodingFact.ASCII, StringEncodingFact.ASCII)
            .matrixRow());
  }

  @Test
  void currentMachineFactsAreExplicitAndUnmeasuredRowsAreScalar() {
    StringKernelPolicy.MachineFacts current = StringKernelPolicy.currentMachineFacts();
    assertFalse(current.cpu().isBlank());
    assertTrue(current.jdkFeature() > 0);
    assertTrue(current.vectorBits() > 0);
    for (StringKernelPolicy.MatrixRow row : new StringKernelPolicy().matrix()) {
      if (row.id().endsWith("-unmeasured")) {
        assertEquals(0.0, row.medianImprovementPercent());
        assertEquals(StringKernelPolicy.Path.SCALAR, row.path());
      }
      assertEquals(StringKernelPolicy.MINIMUM_MARGIN_PERCENT, row.requiredMarginPercent());
    }
  }

  private static DictionaryStringFilter.Entries entriesMatching(
      DictionaryFixture fixture, DictionaryStringFilter.Entries equalityPeer) {
    return new DictionaryStringFilter.Entries() {
      public int entryCount() {
        return 4;
      }

      public boolean isNull(int entry) {
        return entry == 2;
      }

      public ByteStringView openEntry(int entry) {
        return ByteStringView.retain(
            fixture.authority,
            fixture.offsets[entry],
            fixture.lengths[entry],
            StringEncodingFact.UNKNOWN);
      }

      public boolean readableForWholeEvaluation() {
        return true;
      }

      public long generation() {
        return fixture.generation;
      }

      @Override
      public boolean equals(Object other) {
        return other == equalityPeer;
      }

      @Override
      public int hashCode() {
        return equalityPeer.hashCode();
      }
    };
  }

  private static void assertOutput(ValueVector output, boolean[] values, boolean[] validity) {
    assertEquals(values.length, output.count());
    for (int i = 0; i < values.length; i++) {
      assertEquals(!validity[i], output.isNull(i), "validity row " + i);
      if (validity[i]) assertEquals(values[i], output.getBoolean(i), "value row " + i);
    }
  }

  private static final class DictionaryFixture implements AutoCloseable {
    final RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    final MemoryScope scope = MemoryScope.create("dictionary", ScopeRole.QUERY);
    final MemoryGovernor governor = new MemoryGovernor(1 << 20, new MemoryMetrics());
    final MemoryOwner owner =
        MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
    final BufferLease authority = owner.lease();
    final long[] offsets = {0, 1, 3, 3};
    final int[] lengths = {1, 2, 0, 1};
    final int[] opened = new int[4];
    long generation;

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
          return ByteStringView.retain(
              authority, offsets[entry], lengths[entry], StringEncodingFact.UNKNOWN);
        }

        public boolean readableForWholeEvaluation() {
          return readable;
        }

        public long generation() {
          return generation;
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
