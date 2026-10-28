import org.gradle.api.tasks.Exec

// Python harness packaging and the native fixture / oracle tooling drivers.
// All scripts are stdlib-only Python; the native binary is a test/oracle tool
// that lives in the gitignored build cache, never in a distribution.

val nativeWorktree = layout.projectDirectory.file("../.build-cache/src-v0.21.1")
// build_native.py prefers the checksum-pinned release and publishes either it
// or the pinned-source fallback at one canonical path.
val nativeBinary = layout.projectDirectory.file("../.build-cache/native/cli/lbug")
val nativeMetadata = layout.projectDirectory.file("../.build-cache/native/metadata.json")

tasks.register<Exec>("fetchLadybug") {
    group = "fixtures"
    description = "Ensures the pinned ladybug v0.21.1 source worktree in the build cache."
    commandLine(
        "python3",
        "harness/fixtures/fetch_ladybug.py",
        "--checkout",
        layout.projectDirectory.dir("../ladybug").asFile.path,
    )
}

tasks.register<Exec>("buildNative") {
    group = "fixtures"
    description = "Builds and version-verifies the native lbug shell binary."
    commandLine(
        "timeout", "3600",
        "python3",
        "harness/fixtures/build_native.py",
        "--src", nativeWorktree.asFile.path,
        "--jobs", "8",
    )
}

tasks.register<Exec>("generateFixtures") {
    group = "fixtures"
    description = "Regenerates the small deterministic native fixtures and their manifest."
    dependsOn("buildNative")
    commandLine(
        "timeout", "300",
        "python3",
        "harness/fixtures/generate_fixtures.py",
        "--binary", nativeBinary.asFile.path,
        "--binary-metadata", nativeMetadata.asFile.path,
        "--check-determinism",
    )
}

tasks.register<Exec>("compatibilityFixtures") {
    group = "verification"
    description = "Verifies committed fixture bytes against fixtures/data/manifest.json."
    commandLine("timeout", "60", "python3", "../tools/offline_check.py", "harness/verify_fixtures.py")
}

tasks.register<Exec>("differentialTest") {
    group = "verification"
    description = "Runs the recorded oracle scripts against the native fixture database."
    dependsOn("buildNative")
    commandLine(
        "timeout", "600",
        "python3",
        "harness/run_oracle.py",
        "harness/fixtures/oracle/small_db.jsonl",
        "--binary", nativeBinary.asFile.path,
    )
}
