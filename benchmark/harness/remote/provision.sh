#!/usr/bin/env bash
# Prepares a fresh Ubuntu 26.04 (or 24.04) x86-64 instance for the change 104 session (design D1):
# the distribution packages the kit needs and the pinned Temurin JDK 25, verified by SHA-256.
# Idempotent; runs as the login user with passwordless sudo. Downloads nothing else.
set -euo pipefail

JDK_URL="https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.4.1%2B1/OpenJDK25U-jdk_x64_linux_hotspot_25.0.4.1_1.tar.gz"
JDK_SHA256="dbb698396d478e7fa2b1e50f4103324b2a99b90569ee27c33f2261f9215cf41e"
JDK_DIR="$HOME/jdk-25.0.4.1+1"
# Optional profilers of change 124.1 (design D6): instance-only tools, never a build dependency.
ASYNC_PROFILER_URL="https://github.com/async-profiler/async-profiler/releases/download/v4.6/async-profiler-4.6-linux-x64.tar.gz"
ASYNC_PROFILER_SHA256="1e79ed54d8952889a2e74f993d22ee925e3322460d4f37a2ed95bfb88585da36"
ASYNC_PROFILER_DIR="$HOME/async-profiler-4.6-linux-x64"

if [ "$(uname -m)" != "x86_64" ]; then
  echo "the session needs an x86-64 instance, this is $(uname -m)" >&2
  exit 2
fi

sudo DEBIAN_FRONTEND=noninteractive timeout 600 apt-get update -q
sudo DEBIAN_FRONTEND=noninteractive timeout 900 apt-get install -y -q --no-install-recommends \
  python3 make zstd util-linux tmux rsync git curl ca-certificates

python3 - <<'PY'
import sys
if sys.version_info < (3, 12):
    sys.exit(f"python3 is {sys.version.split()[0]}; the kit needs 3.12 or newer")
PY

if [ ! -x "$JDK_DIR/bin/java" ]; then
  mkdir -p "$HOME/downloads"
  tarball="$HOME/downloads/temurin-25.0.4.1+1.tar.gz"
  timeout 900 curl -fsSL --retry 3 -o "$tarball.part" "$JDK_URL"
  echo "$JDK_SHA256  $tarball.part" | sha256sum -c -
  mv "$tarball.part" "$tarball"
  tar -xzf "$tarball" -C "$HOME"
fi
"$JDK_DIR/bin/java" -version 2>&1 | head -n 1
grep -q '^JAVA_VERSION="25.0.4.1"' "$JDK_DIR/release"

# Best effort: a missing profiler is recorded as absent by the session, never fatal here.
sudo DEBIAN_FRONTEND=noninteractive timeout 900 apt-get install -y -q --no-install-recommends \
  "linux-tools-$(uname -r)" linux-tools-common || echo "linux-tools unavailable for $(uname -r)"
sudo sysctl -q -w kernel.perf_event_paranoid=1 kernel.kptr_restrict=0 || echo "sysctl refused"
if [ ! -x "$ASYNC_PROFILER_DIR/bin/asprof" ]; then
  mkdir -p "$HOME/downloads"
  tarball="$HOME/downloads/async-profiler-4.6-linux-x64.tar.gz"
  if timeout 600 curl -fsSL --retry 3 -o "$tarball.part" "$ASYNC_PROFILER_URL" \
      && echo "$ASYNC_PROFILER_SHA256  $tarball.part" | sha256sum -c -; then
    mv "$tarball.part" "$tarball"
    tar -xzf "$tarball" -C "$HOME"
  else
    echo "async-profiler unavailable"
  fi
fi
echo "provisioned: $JDK_DIR"
