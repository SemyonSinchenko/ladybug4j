package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;
import java.util.ArrayList;
import java.util.List;

/**
 * A database's registered storage providers in registration order, the built-in native provider
 * first, and the one a database opens with. Names are unique and case-sensitive.
 *
 * <p>Lifetime: immutable, owned by the database's options.
 */
public final class StorageProviders {

  private static final StorageProviders BUILT_IN =
      new StorageProviders(List.of(NativeStorageProvider.INSTANCE), NativeStorageProvider.INSTANCE);

  private final List<StorageProvider> providers;
  private final StorageProvider selected;

  private StorageProviders(List<StorageProvider> providers, StorageProvider selected) {
    this.providers = providers;
    this.selected = selected;
  }

  /** The built-in providers only, with the native provider selected. */
  public static StorageProviders builtIn() {
    return BUILT_IN;
  }

  /**
   * These providers and then {@code provider}; the selection is unchanged.
   *
   * @throws IllegalArgumentException if a registered provider has the same name, or the name is
   *     blank
   * @throws NullPointerException if {@code provider} or its name is null
   */
  public StorageProviders with(StorageProvider provider) {
    String name = provider.name();
    if (name.isBlank()) {
      throw new IllegalArgumentException("storage provider name is blank");
    }
    if (find(name) != null) {
      throw new IllegalArgumentException("storage provider '" + name + "' is registered twice");
    }
    List<StorageProvider> next = new ArrayList<>(providers);
    next.add(provider);
    return new StorageProviders(List.copyOf(next), selected);
  }

  /**
   * These providers with the one named {@code name} selected.
   *
   * @throws IllegalArgumentException if no provider has that name
   */
  public StorageProviders select(String name) {
    StorageProvider provider = find(name);
    if (provider == null) {
      throw new IllegalArgumentException(
          "storage provider "
              + (name == null ? "null" : "'" + name + "'")
              + " is not one of "
              + names());
    }
    return new StorageProviders(providers, provider);
  }

  /** The provider a database opens with. */
  public StorageProvider selected() {
    return selected;
  }

  /** The registered names in registration order. */
  public List<String> names() {
    List<String> names = new ArrayList<>(providers.size());
    for (StorageProvider provider : providers) {
      names.add(provider.name());
    }
    return names;
  }

  private StorageProvider find(String name) {
    for (StorageProvider provider : providers) {
      if (provider.name().equals(name)) {
        return provider;
      }
    }
    return null;
  }
}
