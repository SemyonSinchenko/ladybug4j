package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.memory.*;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import java.nio.charset.StandardCharsets;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

class DictionaryAndPolicyTest {
  @Test
  void dictionaryEvaluatesDistinctEntriesOnceMapsNullsAndFallsBack() {
    try (DictionaryFixture fixture = new DictionaryFixture()) {
      int[] indexes = {0, 1, 0, 2, 1, 0};
      StringKernelMetrics metrics = new StringKernelMetrics();
      DictionaryStringFilter.Result result =
          DictionaryStringFilter.evaluate(
              fixture.entries(true), indexes, v -> v.length() == 1, metrics);
      assertArrayEquals(new boolean[] {true, false, true, false, false, true}, result.values());
      assertArrayEquals(new boolean[] {true, true, true, false, true, true}, result.validity());
      assertEquals(3, metrics.snapshot().comparisonsAvoided());
      assertEquals(2, metrics.snapshot().scalarRows());

      StringKernelMetrics fallback = new StringKernelMetrics();
      DictionaryStringFilter.Result perRow =
          DictionaryStringFilter.evaluate(
              fixture.entries(false), indexes, v -> v.length() == 1, fallback);
      assertArrayEquals(result.values(), perRow.values());
      assertArrayEquals(result.validity(), perRow.validity());
      assertEquals(1, fallback.snapshot().fallbacks());
      assertEquals(5, fallback.snapshot().scalarRows());
    }
  }

  @Test
  void policyIsDeterministicConservativeAndUnknownOrIndexedStaysScalar() {
    StringKernelPolicy policy = new StringKernelPolicy();
    StringKernelPolicy.Shape dense =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.EQUALS, 80, 3, SelectionForm.ALL, 100, 0);
    assertEquals(
        policy.decide(dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII),
        policy.decide(dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII));
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        policy.decide(dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII).path());
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        policy.decide(dense, StringEncodingFact.UNKNOWN, StringEncodingFact.ASCII).path());
    StringKernelPolicy.Shape indexed =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.EQUALS, 80, 3, SelectionForm.INDEXED, 100, 0);
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        policy.decide(indexed, StringEncodingFact.ASCII, StringEncodingFact.ASCII).path());
    assertEquals(
        StringKernelPolicy.Path.SCALAR,
        StringKernelPolicy.scalarEverywhere()
            .decide(dense, StringEncodingFact.ASCII, StringEncodingFact.ASCII)
            .path());
  }

  private static final class DictionaryFixture implements AutoCloseable {
    final RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    final MemoryScope scope = MemoryScope.create("dictionary", ScopeRole.QUERY);
    final MemoryOwner owner;
    final BufferLease authority;
    final long[] offsets = {0, 1, 3};
    final int[] lengths = {1, 2, 0};

    DictionaryFixture() {
      MemoryGovernor governor = new MemoryGovernor(1024, new MemoryMetrics());
      owner = MemoryOwner.allocate(allocator, 8, MemoryPurpose.DATA, governor, scope);
      authority = owner.lease();
      byte[] bytes = "abb".getBytes(StandardCharsets.UTF_8);
      java.lang.foreign.MemorySegment.copy(
          java.lang.foreign.MemorySegment.ofArray(bytes), 0, authority.segment(), 0, bytes.length);
    }

    DictionaryStringFilter.Entries entries(boolean readable) {
      return new DictionaryStringFilter.Entries() {
        public int entryCount() {
          return 3;
        }

        public boolean isNull(int entry) {
          return entry == 2;
        }

        public ByteStringView openEntry(int entry) {
          return ByteStringView.retain(
              authority, offsets[entry], lengths[entry], StringEncodingFact.ASCII);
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
