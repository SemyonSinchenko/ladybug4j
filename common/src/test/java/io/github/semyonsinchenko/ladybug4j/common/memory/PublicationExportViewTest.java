package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/** Foreign-allocation export views over publication retains: bounds, release signal, lifetime. */
class PublicationExportViewTest {

  private record Fixture(
      RootAllocator owning, MemoryScope scope, MemoryGovernor governor, MemoryOwner owner) {}

  private static Fixture fixture(long size) {
    RootAllocator owning = new RootAllocator(Long.MAX_VALUE);
    MemoryScope scope = MemoryScope.create("test", ScopeRole.RESULT);
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    MemoryOwner owner = MemoryOwner.allocate(owning, size, MemoryPurpose.DATA, governor, scope);
    try (BufferLease lease = owner.lease()) {
      for (int i = 0; i < size / 8; i++) {
        lease.segment().setAtIndex(ValueLayout.JAVA_LONG, i, 100L + i);
      }
    }
    return new Fixture(owning, scope, governor, owner);
  }

  @Test
  void outOfRangeAndOverflowingSlicesAreRejectedBeforeAViewExists() {
    Fixture fixture = fixture(64);
    try (RootAllocator export = new RootAllocator(Long.MAX_VALUE)) {
      PublicationRetain retain = fixture.owner().retainForPublication();
      AtomicInteger released = new AtomicInteger();
      long[][] invalid = {
        {-1, 8}, {0, -1}, {0, 65}, {60, 8}, {65, 0}, {8, Long.MAX_VALUE}, {Long.MAX_VALUE, 2}
      };
      for (long[] range : invalid) {
        assertThrows(
            IndexOutOfBoundsException.class,
            () -> retain.exportView(export, range[0], range[1], released::incrementAndGet));
      }
      assertEquals(0, released.get(), "no view existed, so nothing is released");
      assertEquals(0, export.getAllocatedMemory());
      retain.close();
      assertThrows(
          IllegalStateException.class,
          () -> retain.exportView(export, 0, 8, released::incrementAndGet));
    } finally {
      fixture.scope().close();
      fixture.owning().close();
    }
  }

  @Test
  void onReleaseRunsOnceWhenTheLastArrowReferenceDrops() {
    Fixture fixture = fixture(64);
    try (RootAllocator export = new RootAllocator(Long.MAX_VALUE);
        BufferAllocator child = export.newChildAllocator("vector", 0, Long.MAX_VALUE)) {
      PublicationRetain retain = fixture.owner().retainForPublication();
      AtomicInteger released = new AtomicInteger();
      ArrowBuf view = retain.exportView(export, 16, 24, released::incrementAndGet);
      assertEquals(24, view.capacity());
      assertEquals(102L, view.getLong(0), "the view reads the retained bytes in place");
      assertEquals(104L, view.getLong(16));
      assertEquals(24, export.getAllocatedMemory(), "the export allocator accounts the view");
      // The references a vector loader and an exporter take: one in another allocator, one plain.
      ArrowBuf transferred = view.getReferenceManager().retain(view, child);
      view.getReferenceManager().retain();
      view.close();
      view.getReferenceManager().release();
      assertEquals(0, released.get());
      assertEquals(103L, transferred.getLong(8));
      transferred.close();
      assertEquals(1, released.get());
      assertEquals(0, export.getAllocatedMemory());
      assertEquals(0, child.getAllocatedMemory());
      retain.close();
    } finally {
      fixture.scope().close();
      fixture.owning().close();
    }
  }

  @Test
  void theOwnerStaysAliveAndAccountedUntilThePublicationRetainCloses() {
    Fixture fixture = fixture(64);
    try (RootAllocator export = new RootAllocator(Long.MAX_VALUE)) {
      PublicationRetain retain = fixture.owner().retainForPublication();
      AtomicInteger released = new AtomicInteger();
      ArrowBuf view = retain.exportView(export, 0, 64, released::incrementAndGet);
      ArrowBuf empty = retain.exportView(export, 64, 0, released::incrementAndGet);
      assertEquals(0, empty.capacity());
      fixture.scope().close();
      assertTrue(fixture.owner().isClosed());
      long accounted = fixture.governor().metrics().snapshot().currentBytes();
      assertTrue(accounted > 0, "the retain defers the owner's release");
      assertEquals(107L, view.getLong(56));
      view.close();
      empty.close();
      assertEquals(2, released.get());
      assertEquals(accounted, fixture.governor().metrics().snapshot().currentBytes());
      retain.close();
      assertEquals(0, fixture.governor().metrics().snapshot().currentBytes());
      assertEquals(0, fixture.owning().getAllocatedMemory());
    } finally {
      fixture.owning().close();
    }
  }

  @Test
  void aLeaseTakesAPublicationRetainOnlyWhileOpen() {
    Fixture fixture = fixture(16);
    try {
      BufferLease lease = fixture.owner().lease();
      PublicationRetain retain = lease.retainForPublication();
      assertEquals(fixture.owner().allocationId(), retain.allocationId());
      lease.close();
      assertThrows(IllegalStateException.class, lease::retainForPublication);
      fixture.scope().close();
      assertTrue(fixture.governor().metrics().snapshot().currentBytes() > 0);
      retain.close();
      assertEquals(0, fixture.governor().metrics().snapshot().currentBytes());
    } finally {
      fixture.owning().close();
    }
  }

  @Test
  void noPublicMethodOfTheRetainOrLeaseReturnsAnAddressExceptTheDiagnosticOne() {
    for (Class<?> type : new Class<?>[] {PublicationRetain.class, BufferLease.class}) {
      for (Method method : type.getDeclaredMethods()) {
        if (!Modifier.isPublic(method.getModifiers())) {
          continue;
        }
        if (method.getName().toLowerCase().contains("address")) {
          assertEquals("addressForDiagnostics", method.getName(), type + "." + method);
        }
      }
    }
  }
}
