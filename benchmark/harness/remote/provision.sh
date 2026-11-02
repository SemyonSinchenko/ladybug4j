#!/usr/bin/env bash
# Prepares a fresh Ubuntu 26.04 (or 24.04) x86-64 instance for the change 104 session (design D1):
# the distribution packages the kit needs and the pinned Temurin JDK 25, verified by SHA-256.
# Idempotent; runs as the login user with passwordless sudo. Downloads nothing else.
set -euo pipefail

JDK_URL="https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.4.1%2B1/OpenJDK25U-jdk_x64_linux_hotspot_25.0.4.1_1.tar.gz"
JDK_SHA256="dbb698396d478e7fa2b1e50f4103324b2a99b90569ee27c33f2261f9215cf41e"
JDK_DIR="$HOME/jdk-25.0.4.1+1"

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
echo "provisioned: $JDK_DIR"
