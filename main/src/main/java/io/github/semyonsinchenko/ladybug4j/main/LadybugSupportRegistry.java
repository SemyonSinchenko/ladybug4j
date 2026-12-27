package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.BinderContracts;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogContracts;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenContracts;
import io.github.semyonsinchenko.ladybug4j.common.CommonContracts;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionContracts;
import io.github.semyonsinchenko.ladybug4j.function.FunctionContracts;
import io.github.semyonsinchenko.ladybug4j.graph.GraphContracts;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerContracts;
import io.github.semyonsinchenko.ladybug4j.parser.ParserContracts;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerContracts;
import io.github.semyonsinchenko.ladybug4j.processor.ProcessorContracts;
import io.github.semyonsinchenko.ladybug4j.s3.S3Contracts;
import io.github.semyonsinchenko.ladybug4j.storage.StorageContracts;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.TransactionContracts;
import io.github.semyonsinchenko.ladybug4j.tools.ToolsContracts;
import io.github.semyonsinchenko.ladybug4j.webhdfs.WebHdfsContracts;
import java.util.ArrayList;
import java.util.List;

/**
 * The composition root of the support registry.
 *
 * <p>{@code main} constructs the complete registry explicitly from the per-module catalogs; {@code
 * common} never discovers classes or depends upward. Every runtime contract catalog is included
 * exactly once; build/support projects without runtime contracts contribute nothing.
 */
public final class LadybugSupportRegistry {

  private LadybugSupportRegistry() {}

  /** Builds the complete support registry from every runtime module's catalog. */
  public static SupportRegistry build() {
    List<SupportEntry> entries = new ArrayList<>();
    entries.addAll(CommonContracts.all());
    entries.addAll(ParserContracts.all());
    entries.addAll(BinderContracts.all());
    entries.addAll(CatalogContracts.all());
    entries.addAll(FunctionContracts.all());
    entries.addAll(PlannerContracts.all());
    entries.addAll(OptimizerContracts.all());
    entries.addAll(StorageContracts.all());
    entries.addAll(TransactionContracts.all());
    entries.addAll(ExpressionContracts.all());
    entries.addAll(ProcessorContracts.all());
    entries.addAll(GraphContracts.all());
    if (CodegenSupport.AVAILABLE) {
      entries.addAll(CodegenContracts.all());
    }
    if (OptionalModule.TOOLS.present) {
      entries.addAll(ToolsContracts.all());
    }
    if (OptionalModule.S3.present) {
      entries.addAll(S3Contracts.all());
    }
    if (OptionalModule.WEBHDFS.present) {
      entries.addAll(WebHdfsContracts.all());
    }
    entries.addAll(MainContracts.all());
    return SupportRegistry.of(entries);
  }
}
