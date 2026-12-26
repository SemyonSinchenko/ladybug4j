package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class StorageContractsTest {

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(StorageContracts.all());
    assertEquals(StorageContracts.all().size(), registry.size());
  }

  @Test
  void databaseHeaderScopePublishesTheReleaseGeometry() {
    String scope = StorageContracts.DATABASE_HEADER.supportedScope();
    assertTrue(
        scope.endsWith(
            "(49 bytes total); v0.22.1 release geometry: 4096-byte pages, 2048-slot vectors, "
                + "131072-row node groups"),
        scope);
  }
}
