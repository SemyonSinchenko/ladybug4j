# Proposal: Delete stale generated kernel sources

Status: draft stub, from the merge of `main` into the codegen block (2026-12-31); not implemented;
unplaced. Still open on 2027-01-01: `generateInterpreterKernels` (`expression/build.gradle.kts`)
declares its output directory and never empties it.

## Why

After the merge, `./gradlew check` failed in `:expression:compileJava` on the maintainer's laptop
container with `cannot find symbol RegexDefinitions.replaceRaw(...)` in
`expression/build/generated/sources/kernels/java/main/.../RegexpReplaceRawKernels.java`. That file
was written on 2026-12-28 by an earlier `generateInterpreterKernels` run; the kernel it came from
no longer exists, and the generator wrote no new version of it. `generateInterpreterKernels`
(`expression/build.gradle.kts`, `JavaExec` of `InterpreterKernelGenerator`) declares the directory
as its output but never empties it, so a source for a removed or renamed kernel stays in the
`main` source set until `build/` is deleted. A fresh clone does not hit it; every incremental
build across such a change does. Deleting `expression/build/generated/sources/kernels` fixed the
build.

## What Changes (candidate)

1. Empty the output directory at the start of the task (a `doFirst` delete, or the generator
   deleting its own directory before writing), so the directory holds exactly the current kernels.
2. Check the other build-time generators (fixtures, manifests, any other generated source set) for
   the same pattern.
3. A build test or a check that the generated directory contains only files the generator wrote in
   its last run.

## Capabilities

`project/build` (candidate: generated sources hold only the current generator output).
