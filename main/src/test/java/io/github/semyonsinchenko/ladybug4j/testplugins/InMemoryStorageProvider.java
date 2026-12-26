package io.github.semyonsinchenko.ladybug4j.testplugins;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.StatisticsProvider;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageHandle;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A test storage provider over in-memory tables, which proves the storage SPI from outside the
 * native provider: it ignores the path, hands out the tables of {@code tables}, counts its reads,
 * and gives exact statistics when {@code withStatistics}, none otherwise.
 */
public final class InMemoryStorageProvider implements StorageProvider {

  private final String name;
  private final InMemoryTables tables;
  private final boolean withStatistics;
  private final AtomicInteger opened = new AtomicInteger();
  private final AtomicInteger closed = new AtomicInteger();
  private final AtomicInteger openReads = new AtomicInteger();

  public InMemoryStorageProvider(String name, InMemoryTables tables, boolean withStatistics) {
    this.name = name;
    this.tables = tables;
    this.withStatistics = withStatistics;
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public StorageHandle open(String location, StorageContext context) {
    opened.incrementAndGet();
    return withStatistics ? new StatisticsHandle() : new Handle();
  }

  /** Handles opened so far. */
  public int opened() {
    return opened.get();
  }

  /** Handles closed so far. */
  public int closed() {
    return closed.get();
  }

  /** Reads started and not released yet. */
  public int openReads() {
    return openReads.get();
  }

  private class Handle implements StorageHandle {

    private final AtomicLong reads = new AtomicLong();
    private boolean isClosed;

    @Override
    public CatalogSnapshot catalog() {
      return tables.catalog();
    }

    @Override
    public Map<Long, NodeTableSource> nodeTables() {
      return tables.nodeTables();
    }

    @Override
    public Map<Long, List<RelTableSource>> relTables() {
      return tables.relTables();
    }

    @Override
    public ReadSnapshot beginRead() {
      long sequence = reads.incrementAndGet();
      openReads.incrementAndGet();
      return new ReadSnapshot() {
        private boolean released;

        @Override
        public long sequence() {
          return sequence;
        }

        @Override
        public synchronized void release() {
          if (!released) {
            released = true;
            openReads.decrementAndGet();
          }
        }
      };
    }

    @Override
    public void close() {
      if (!isClosed) {
        isClosed = true;
        closed.incrementAndGet();
      }
    }
  }

  private final class StatisticsHandle extends Handle implements StatisticsProvider {

    private final PlannerStatistics statistics = InMemoryStatistics.of(InMemoryStorage.of(tables));

    @Override
    public PlannerStatistics collect(BoundStatement statement) {
      return statistics;
    }
  }
}
