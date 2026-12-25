package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.spill.InvalidSpillOptionsException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
import io.github.semyonsinchenko.ladybug4j.main.ByteSources;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.FunctionLibraries;
import io.github.semyonsinchenko.ladybug4j.main.ResultFormats;
import io.github.semyonsinchenko.ladybug4j.main.StorageProviders;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * The engine options a client opens a database with, checked before anything is opened. {@link
 * ClientSession#open} and the public {@code api.DatabaseOptions} both build their options here, so
 * a client sees one set of checks and messages.
 */
public final class OpenOptions {

  private OpenOptions() {}

  /**
   * The default database options with the given engine options; arguments as {@link
   * ClientSession#open} documents them.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for any argument outside its
   *     domain
   */
  public static DatabaseOptions of(
      long memoryBudgetBytes,
      int maxThreads,
      String codegenMode,
      String[] optimizerRules,
      String[] disabledOptimizerRules,
      String spillDirectory,
      long maxSpillBytes) {
    if (memoryBudgetBytes < Limits.MIN_MEMORY_BUDGET_BYTES) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "memory budget "
              + memoryBudgetBytes
              + " bytes is below the minimum of "
              + Limits.MIN_MEMORY_BUDGET_BYTES
              + " bytes");
    }
    if (maxThreads < 0) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "worker count " + maxThreads + " is negative; 0 selects the default");
    }
    CodegenOptions codegen = codegenOptions(OpenMode.named(codegenMode));
    ExecutionOptions execution =
        maxThreads == 0 ? ExecutionOptions.defaults() : ExecutionOptions.withThreads(maxThreads);
    OptimizerRules rules = optimizerRules(optimizerRules, disabledOptimizerRules);
    return DatabaseOptions.defaults()
        .withMemoryBudgetBytes(memoryBudgetBytes)
        .withExecution(execution)
        .withCodegen(codegen)
        .withOptimizerRules(rules)
        .withSpill(spillOptions(spillDirectory, maxSpillBytes));
  }

  /**
   * Opens the database at {@code location} read-only with {@code options}: a plain local path, or
   * {@code scheme://rest} served by a registered byte source.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a location whose scheme
   *     no byte source serves, or a spill directory that is a file or cannot be created; {@link
   *     ClientErrorCodes#OPEN} for a pending WAL or shadow artifact or an unsupported or malformed
   *     file; any other failure as {@link ClientErrors#map} maps it. Nothing stays open
   */
  public static Database open(String location, DatabaseOptions options) {
    try {
      options.byteSources().forLocation(location);
    } catch (IllegalArgumentException unknownScheme) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, unknownScheme.getMessage());
    }
    try {
      return Database.open(location, options);
    } catch (InvalidSpillOptionsException invalidSpill) {
      // The spill directory is checked before any database file is opened.
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalidSpill.getMessage());
    } catch (Throwable failure) {
      throw ClientErrors.mapOpen(failure);
    }
  }

  /**
   * The name of the engine's default codegen mode, one of the names {@link #of} accepts: {@code
   * INTERPRETED} without the {@code codegen} module.
   */
  public static String defaultCodegenMode() {
    return DatabaseOptions.codegenAvailable()
        ? CodegenOptions.defaults().mode().name()
        : OpenMode.INTERPRETED.name();
  }

  /**
   * The code generation options of {@code mode}; none for interpreted execution without the {@code
   * codegen} module, where every other mode is refused.
   */
  private static CodegenOptions codegenOptions(OpenMode mode) {
    if (!DatabaseOptions.codegenAvailable()) {
      if (mode != OpenMode.INTERPRETED) {
        throw new ClientException(
            ClientErrorCodes.INVALID_ARGUMENT,
            "codegen mode '" + mode + "' needs code generation, which is not installed");
      }
      return null;
    }
    return switch (mode) {
      case INTERPRETED -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED);
      case EAGER -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER);
      case TIERED -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED);
      case ADAPTIVE -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.ADAPTIVE);
      case VERIFY -> CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true);
    };
  }

  private static SpillOptions spillOptions(String spillDirectory, long maxSpillBytes) {
    if (spillDirectory == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "spill directory is null");
    }
    try {
      return new SpillOptions(
          spillDirectory.isEmpty() ? null : Path.of(spillDirectory), maxSpillBytes);
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
  }

  /**
   * The rules {@code names} on and {@code disabled} off, checked here so a bad name opens nothing.
   */
  private static OptimizerRules optimizerRules(String[] names, String[] disabled) {
    if (names == null
        || Arrays.asList(names).contains(null)
        || disabled == null
        || Arrays.asList(disabled).contains(null)) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "optimizer rules are null or hold a null name");
    }
    OptimizerRules rules = OptimizerRules.of(List.of(names), List.of(disabled), List.of());
    try {
      rules.sequence();
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
    return rules;
  }

  /**
   * {@code options} with the plugin optimizer rules, result formats, storage providers, byte
   * sources, function libraries and table functions of {@code plugins} added in order, then, when
   * discovery is on, every {@link OptimizerRule}, {@link ResultFormat}, {@link StorageProvider},
   * {@link ByteSourceProvider}, {@link FunctionLibrary} and {@link TableFunction} {@link
   * ServiceLoader} finds, and the named storage provider selected; the whole rule set and every
   * name are checked here so a bad plugin opens nothing. Discovery is off unless asked for, so the
   * class path never changes a plan silently.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a rule without a name or
   *     placement, a clashing rule, format, provider, library or function name or byte source
   *     scheme, a function a plugin may not register, an unknown anchor, an unknown storage
   *     provider name, or a provider that cannot be loaded
   */
  public static DatabaseOptions withPlugins(DatabaseOptions options, Plugins plugins) {
    OptimizerRules configured = options.optimizerRules();
    ResultFormats formats = options.resultFormats();
    StorageProviders providers = options.storageProviders();
    ByteSources byteSources = options.byteSources();
    FunctionLibraries libraries = options.functionLibraries();
    try {
      for (OptimizerRule rule : plugins.rules()) {
        configured = configured.withUserRule(rule);
      }
      for (ResultFormat format : plugins.formats()) {
        formats = formats.with(format);
      }
      for (StorageProvider provider : plugins.providers()) {
        providers = providers.with(provider);
      }
      for (ByteSourceProvider source : plugins.byteSources()) {
        byteSources = byteSources.with(source);
      }
      for (FunctionLibrary library : plugins.functionLibraries()) {
        libraries = libraries.with(library);
      }
      for (TableFunction function : plugins.tableFunctions()) {
        libraries = libraries.withTableFunction(function);
      }
      if (plugins.discover()) {
        for (OptimizerRule rule : ServiceLoader.load(OptimizerRule.class)) {
          configured = configured.withUserRule(rule);
        }
        for (ResultFormat format : ServiceLoader.load(ResultFormat.class)) {
          formats = formats.with(format);
        }
        for (StorageProvider provider : ServiceLoader.load(StorageProvider.class)) {
          providers = providers.with(provider);
        }
        for (ByteSourceProvider source : ServiceLoader.load(ByteSourceProvider.class)) {
          byteSources = byteSources.with(source);
        }
        for (FunctionLibrary library : ServiceLoader.load(FunctionLibrary.class)) {
          libraries = libraries.with(library);
        }
        for (TableFunction function : ServiceLoader.load(TableFunction.class)) {
          libraries = libraries.withTableFunction(function);
        }
      }
      configured.sequence();
      libraries.tableFunctions(libraries.registry());
      providers = providers.select(plugins.storageProvider());
    } catch (IllegalArgumentException | NullPointerException | ServiceConfigurationError invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
    return options
        .withOptimizerRules(configured)
        .withResultFormats(formats)
        .withStorageProviders(providers)
        .withByteSources(byteSources)
        .withFunctionLibraries(libraries);
  }

  /**
   * The plugin objects and plugin settings of the public options: rules, formats, providers, byte
   * sources, function libraries and table functions in the order given, the name of the storage
   * provider to open with, and whether to discover more.
   */
  public record Plugins(
      List<OptimizerRule> rules,
      List<ResultFormat> formats,
      List<StorageProvider> providers,
      List<ByteSourceProvider> byteSources,
      List<FunctionLibrary> functionLibraries,
      List<TableFunction> tableFunctions,
      String storageProvider,
      boolean discover) {}

  /** The code generation modes a client opens with; names are exact and case-sensitive. */
  private enum OpenMode {
    INTERPRETED,
    EAGER,
    TIERED,
    ADAPTIVE,
    VERIFY;

    static OpenMode named(String name) {
      for (OpenMode mode : values()) {
        if (mode.name().equals(name)) {
          return mode;
        }
      }
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "codegen mode "
              + (name == null ? "null" : "'" + name + "'")
              + " is not one of INTERPRETED, EAGER, TIERED, ADAPTIVE, VERIFY");
    }
  }
}
