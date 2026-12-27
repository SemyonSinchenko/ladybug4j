# Proposal

Status: draft stub from change 362 (2026-12-26), a question for the maintainer.

## Why

Draft 362 planned to make the three `ClientException` constructors package-private behind a
factory in `main.client`, and to take the seven `DatabaseOptions` read-back getters (`settings`,
`optimizerRules`, `resultFormats`, `storageProviders`, `byteSources`, `functionLibraries`,
`tableFunctions`) out of the public type. Both are used across packages of the same module:
`main.client` constructs `ClientException` at 58 sites, and `main.Database`, `main.Connection`,
`main.client.OpenOptions` and `benchmark` read the getters. Java has no access level between
"package" and "public" inside one module, so hiding them needs one of:

1. a static accessor in a non-exported package that each `api` class installs from its static
   initializer (the JDK's `SharedSecrets` pattern): mutable global state and class-initialization
   ordering, which `AGENTS.md` rules out as ceremony;
2. moving the construction and the reads into `api` itself (the error mapping of `main.client` and
   the option application of `main.Database`), which inverts today's direction (`api` is a facade
   over `main`) and moves about 1,000 lines;
3. leaving them public: read-back of an options object and public exception constructors are
   ordinary Java API, and the types they name are already public (`spi` interfaces, `String`).

## Recommendation

Option 3, with the "Public Java API" requirement naming the getters and the constructors as part of
the API. The maintainer decides; nothing is implemented until then.

## Non-goals

- Changing error codes or option validation.
