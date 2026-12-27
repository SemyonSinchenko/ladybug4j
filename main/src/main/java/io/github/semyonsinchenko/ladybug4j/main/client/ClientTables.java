package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.parser.Completions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/** Builds the fixed-schema tables of {@link ClientSession}. */
final class ClientTables {

  /** Case-insensitive name order, with the exact name breaking ties so the order is total. */
  private static final Comparator<String> NAME_ORDER =
      String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder());

  private ClientTables() {}

  static ClientTable catalog(Database database) {
    List<String> tables = new ArrayList<>();
    List<String> kinds = new ArrayList<>();
    List<String> properties = new ArrayList<>();
    List<String> types = new ArrayList<>();
    List<String> support = new ArrayList<>();
    List<Boolean> primaryKeys = new ArrayList<>();
    List<String> indexModes = new ArrayList<>();
    for (CatalogEntry entry : database.catalog().catalog().tableEntriesById().values()) {
      String kind;
      String primaryKeyName;
      switch (entry.payload()) {
        case CatalogEntry.NodeTablePayload node -> {
          kind = "NODE";
          primaryKeyName = node.primaryKeyName();
        }
        case CatalogEntry.RelGroupPayload _ -> {
          kind = "REL";
          primaryKeyName = null;
        }
        case CatalogEntry.IndexPayload _,
            CatalogEntry.SequencePayload _,
            CatalogEntry.TypePayload _,
            CatalogEntry.MacroPayload _,
            CatalogEntry.GraphPayload _ -> {
          continue;
        }
      }
      long tableId = entry.oid().value();
      List<IndexDescriptor> indexes = database.indexDescriptors(tableId);
      CatalogEntry.PropertyCollection collection = entry.payload().properties();
      for (CatalogEntry.PropertyDefinition property : collection.definitions()) {
        tables.add(entry.name());
        kinds.add(kind);
        properties.add(property.name());
        types.add(property.type().toString());
        support.add(property.type().isValueSupported() ? "SUPPORTED" : "UNSUPPORTED");
        primaryKeys.add(primaryKeyName != null && primaryKeyName.equalsIgnoreCase(property.name()));
        indexModes.add(indexMode(indexes, collection.columnIdOf(property.propertyId())));
      }
    }
    return new ClientTable(
        List.of(
            ClientTable.Column.strings("table", tables.toArray(String[]::new)),
            ClientTable.Column.strings("kind", kinds.toArray(String[]::new)),
            ClientTable.Column.strings("property", properties.toArray(String[]::new)),
            ClientTable.Column.strings("type", types.toArray(String[]::new)),
            ClientTable.Column.strings("support", support.toArray(String[]::new)),
            ClientTable.Column.bools("primary_key", booleans(primaryKeys)),
            ClientTable.Column.strings("index_mode", indexModes.toArray(String[]::new))));
  }

  /** The effective mode of the first single-key index on {@code columnId}, or null. */
  private static String indexMode(List<IndexDescriptor> indexes, int columnId) {
    for (IndexDescriptor index : indexes) {
      if (index.info().isSingleKey() && index.info().columnId() == columnId) {
        return index.effectiveMode().name();
      }
    }
    return null;
  }

  static ClientTable completions(Database database, Completions completions, String word) {
    List<String> candidates = new ArrayList<>();
    List<String> kinds = new ArrayList<>();
    add(candidates, kinds, "KEYWORD", completions.keywords(), word);
    Completions.IdentifierPosition position = completions.identifier();
    Catalog catalog = database.catalog().catalog();
    boolean any = position == Completions.IdentifierPosition.OTHER;
    if (any || position == Completions.IdentifierPosition.NODE_LABEL) {
      add(candidates, kinds, "LABEL", names(catalog.nodeTables()), word);
    }
    if (any || position == Completions.IdentifierPosition.REL_TYPE) {
      add(candidates, kinds, "REL_TYPE", names(catalog.relGroups()), word);
    }
    if (any || position == Completions.IdentifierPosition.PROPERTY) {
      List<CatalogEntry> tables = new ArrayList<>(catalog.nodeTables());
      tables.addAll(catalog.relGroups());
      List<String> propertyNames = new ArrayList<>();
      for (CatalogEntry table : tables) {
        for (CatalogEntry.PropertyDefinition property :
            table.payload().properties().definitions()) {
          propertyNames.add(property.name());
        }
      }
      add(candidates, kinds, "PROPERTY", propertyNames, word);
    }
    long[] replaceStarts = new long[candidates.size()];
    Arrays.fill(replaceStarts, completions.replaceStart());
    return new ClientTable(
        List.of(
            ClientTable.Column.strings("candidate", candidates.toArray(String[]::new)),
            ClientTable.Column.strings("kind", kinds.toArray(String[]::new)),
            ClientTable.Column.int64s("replace_start", replaceStarts)));
  }

  private static List<String> names(List<CatalogEntry> entries) {
    List<String> names = new ArrayList<>();
    for (CatalogEntry entry : entries) {
      names.add(entry.name());
    }
    return names;
  }

  /** Appends the distinct {@code names} that start with {@code word}, case-insensitively. */
  private static void add(
      List<String> candidates, List<String> kinds, String kind, List<String> names, String word) {
    TreeSet<String> matching = new TreeSet<>(NAME_ORDER);
    for (String name : names) {
      if (name.regionMatches(true, 0, word, 0, word.length())) {
        matching.add(name);
      }
    }
    for (String name : matching) {
      candidates.add(name);
      kinds.add(kind);
    }
  }

  /** One {@code line} row per line of {@code text}; a final line break ends the last line. */
  static ClientTable lines(String text) {
    String[] lines = text.split("\n", -1);
    int count = text.endsWith("\n") ? lines.length - 1 : lines.length;
    return new ClientTable(
        List.of(ClientTable.Column.strings("line", Arrays.copyOf(lines, count))));
  }

  static ClientTable profile(PhysicalPlan plan, QueryProfile profile) {
    List<Long> pipelines = new ArrayList<>();
    List<Long> operators = new ArrayList<>();
    List<String> operatorNames = new ArrayList<>();
    List<String> metrics = new ArrayList<>();
    List<Long> values = new ArrayList<>();
    for (Pipeline pipeline : plan.pipelines()) {
      int id = pipeline.id();
      long[] pipelineValues = {
        profile.pipelineWallNanos(id),
        profile.pipelineCpuNanos(id),
        profile.pipelineWorkers(id),
        profile.pipelineMemoryHighWater(id)
      };
      String[] pipelineMetrics = {"wall_nanos", "cpu_nanos", "workers", "memory_high_water_bytes"};
      for (int i = 0; i < pipelineMetrics.length; i++) {
        pipelines.add((long) id);
        operators.add(-1L);
        operatorNames.add(null);
        metrics.add(pipelineMetrics[i]);
        values.add(pipelineValues[i]);
      }
      for (PhysicalOperator operator : pipeline.operators()) {
        for (QueryProfile.Metric metric : QueryProfile.Metric.values()) {
          pipelines.add((long) id);
          operators.add((long) operator.id());
          operatorNames.add(operator.type().name());
          metrics.add(metric.name().toLowerCase(Locale.ROOT));
          values.add(profile.get(metric, operator.id()));
        }
      }
    }
    return new ClientTable(
        List.of(
            ClientTable.Column.int64s("pipeline", longs(pipelines)),
            ClientTable.Column.int64s("operator", longs(operators)),
            ClientTable.Column.strings("operator_name", operatorNames.toArray(String[]::new)),
            ClientTable.Column.strings("metric", metrics.toArray(String[]::new)),
            ClientTable.Column.int64s("value", longs(values))));
  }

  static ClientTable memoryStatus(MemoryStatus status) {
    List<String> sections = new ArrayList<>();
    List<String> names = new ArrayList<>();
    List<String> pools = new ArrayList<>();
    List<String> metrics = new ArrayList<>();
    List<Long> values = new ArrayList<>();
    String[] budgetMetrics = {
      "budget_bytes",
      "query_limit_bytes",
      "total_bytes",
      "export_interop_copy_bytes",
      "export_copied_bytes"
    };
    long[] budgetValues = {
      status.budgetBytes(),
      status.queryLimitBytes(),
      status.totalBytes(),
      status.exportInteropCopyBytes(),
      status.exportCopiedBytes()
    };
    for (int i = 0; i < budgetMetrics.length; i++) {
      sections.add("BUDGET");
      names.add("budget");
      pools.add(null);
      metrics.add(budgetMetrics[i]);
      values.add(budgetValues[i]);
    }
    MemoryStatus.SharedBudgetStatus shared = status.shared();
    if (shared.budgetBytes() > 0) {
      String[] sharedMetrics = {"budget_bytes", "total_bytes", "database_count"};
      long[] sharedValues = {shared.budgetBytes(), shared.totalBytes(), shared.databases()};
      for (int i = 0; i < sharedMetrics.length; i++) {
        sections.add("BUDGET");
        names.add("shared");
        pools.add(null);
        metrics.add(sharedMetrics[i]);
        values.add(sharedValues[i]);
      }
    }
    String[] poolMetrics = {
      "share_bytes",
      "current_bytes",
      "high_water_bytes",
      "eviction_count",
      "evicted_bytes",
      "denial_count",
      "wait_count",
      "wait_nanos"
    };
    for (MemoryStatus.PoolStatus pool : status.pools()) {
      long[] poolValues = {
        pool.shareBytes(),
        pool.currentBytes(),
        pool.highWaterBytes(),
        pool.evictionCount(),
        pool.evictedBytes(),
        pool.denialCount(),
        pool.waitCount(),
        pool.waitNanos()
      };
      for (int i = 0; i < poolMetrics.length; i++) {
        sections.add("POOL");
        names.add(pool.pool().name());
        pools.add(pool.pool().name());
        metrics.add(poolMetrics[i]);
        values.add(poolValues[i]);
      }
    }
    for (MemoryStatus.HolderStatus holder : status.holders()) {
      sections.add("HOLDER");
      names.add(holder.name());
      pools.add(holder.pool().name());
      metrics.add("bytes");
      values.add(holder.bytes());
    }
    MemoryStatus.SpillStatus spill = status.spill();
    String spillName = spill.directory() == null ? "off" : spill.directory();
    String[] spillMetrics = {"quota_bytes", "used_bytes", "high_water_bytes"};
    long[] spillValues = {spill.quotaBytes(), spill.usedBytes(), spill.highWaterBytes()};
    for (int i = 0; i < spillMetrics.length; i++) {
      sections.add("SPILL");
      names.add(spillName);
      pools.add(null);
      metrics.add(spillMetrics[i]);
      values.add(spillValues[i]);
    }
    for (MemoryStatus.QueryMemory query : status.queries()) {
      String[] queryMetrics = {"spillable_bytes", "pinned_bytes", "working_bytes", "spilled_bytes"};
      long[] queryValues = {
        query.spillableBytes(), query.pinnedBytes(), query.workingBytes(), query.spilledBytes()
      };
      for (int i = 0; i < queryMetrics.length; i++) {
        sections.add("QUERY");
        names.add(query.name());
        pools.add("EXECUTION");
        metrics.add(queryMetrics[i]);
        values.add(queryValues[i]);
      }
    }
    return new ClientTable(
        List.of(
            ClientTable.Column.strings("section", sections.toArray(String[]::new)),
            ClientTable.Column.strings("name", names.toArray(String[]::new)),
            ClientTable.Column.strings("pool", pools.toArray(String[]::new)),
            ClientTable.Column.strings("metric", metrics.toArray(String[]::new)),
            ClientTable.Column.int64s("value", longs(values))));
  }

  private static long[] longs(List<Long> values) {
    long[] out = new long[values.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = values.get(i);
    }
    return out;
  }

  private static boolean[] booleans(List<Boolean> values) {
    boolean[] out = new boolean[values.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = values.get(i);
    }
    return out;
  }
}
