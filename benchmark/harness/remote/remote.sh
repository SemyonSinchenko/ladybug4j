#!/usr/bin/env bash
# Local side of a matrix session (change 005): sync the working tree to a benchmark instance,
# provision it, build the benchmark jar, run one matrix plan inside tmux, watch it, and copy the
# results back.
#
#   remote.sh <user@host> <key file> sync <tree>          copy the repository into ~/<tree> (no .git,
#                                                          caches, builds, ladybug/); a new tree each
#                                                          time a run uses the old one
#   remote.sh <user@host> <key file> provision            install the packages, the pinned JDK and
#                                                          async-profiler
#   remote.sh <user@host> <key file> build <tree>         build the benchmark jar in ~/<tree>
#   remote.sh <user@host> <key file> start <tree> <plan>  run plans/<plan>.json into ~/matrix/<plan>
#   remote.sh <user@host> <key file> status <plan>        the DONE marker, the log tail, Java processes
#   remote.sh <user@host> <key file> fetch <plan> <dir>   copy ~/matrix/<plan> into <dir>
#   remote.sh <user@host> <key file> restore-idle <plan>  restore the recorded CPU idle states
#
# The tree's .build-cache links to ~/ladybug4j/.build-cache, where the datasets are built. A run keeps
# going when the connection drops; `start` again resumes it. Stop an instance only after `status`
# shows DONE and no Java process.
set -euo pipefail

if [ $# -lt 3 ]; then
  sed -n '2,20p' "$0"
  exit 2
fi
host="$1"
key="$2"
command="$3"
repo="$(cd "$(dirname "$0")/../../.." && pwd)"
known_hosts="${TMPDIR:-/tmp}/known_hosts_matrix"
ssh_options=(-i "$key" -o UserKnownHostsFile="$known_hosts" -o StrictHostKeyChecking=accept-new
  -o ConnectTimeout=20 -o ServerAliveInterval=30 -o BatchMode=yes)
# Commands bound their own long steps; the default bounds a quick remote command.
remote() { timeout "${remote_timeout:-120}" ssh "${ssh_options[@]}" "$host" "$@"; }
argc=$#
need() { [ "$argc" -ge "$1" ] || { echo "$command needs: $2" >&2; exit 2; }; }

case "$command" in
  sync)
    need 4 "<tree>"
    timeout 1800 rsync -az -e "ssh ${ssh_options[*]}" \
      --exclude=/.git --exclude=/.build-cache --exclude=build/ --exclude=/ladybug/ \
      --exclude=.gradle/ --exclude=/.agents-memory/ --exclude=/.agents --exclude=/.claude \
      --exclude=/.claude-container --exclude=/.codex-container --exclude=/.dsh --exclude=/.mas \
      --exclude=/.agent-shell --exclude=/.lb4j-logs --exclude=/history.txt \
      --exclude='*.lbdb' --exclude=__pycache__/ --exclude=.venv/ --exclude=agent-key.pem \
      --exclude='/aws-session-key*' --exclude=/.aws-bench/ \
      "$repo/" "$host:$4/"
    remote "ln -sfn ~/ladybug4j/.build-cache ~/$4/.build-cache"
    ;;
  provision)
    remote_timeout=1800 remote "bash -s" < "$repo/benchmark/harness/remote/provision.sh"
    ;;
  build)
    need 4 "<tree>"
    remote_timeout=1600 remote "cd ~/$4 && JAVA_HOME=~/jdk-25.0.4.1+1 timeout 1500 ./gradlew :benchmark:fatJarWithBenchmark \
      --no-daemon -q < /dev/null"
    ;;
  start)
    need 5 "<tree> <plan>"
    remote "tmux has-session -t matrix-$5 2>/dev/null && echo 'already running' && exit 0;
      cd ~/$4 && timeout 60 python3 benchmark/harness/matrix/matrix.py check || exit 1;
      tmux new-session -d -s matrix-$5 \
        'exec < /dev/null; JAVA_HOME=~/jdk-25.0.4.1+1 python3 benchmark/harness/matrix/matrix.py run \
          --plan benchmark/harness/matrix/plans/$5.json --results ~/matrix/$5 >> ~/matrix/$5.console 2>&1'
      echo started"
    ;;
  status)
    need 4 "<plan>"
    remote "cat ~/matrix/$4/DONE.json 2>/dev/null || echo 'no DONE marker'; tail -n 5 ~/matrix/$4/matrix.log;
      echo \"java processes: \$(pgrep -c -x java || true)\"; df -h / | tail -1"
    ;;
  fetch)
    need 5 "<plan> <dir>"
    mkdir -p "$5"
    timeout 3600 rsync -az --no-owner --no-group -e "ssh ${ssh_options[*]}" "$host:matrix/$4/" "$5/"
    ;;
  restore-idle)
    need 4 "<plan>"
    remote "python3 ~/ladybug4j/benchmark/harness/matrix/matrix.py restore-idle --results ~/matrix/$4"
    ;;
  *)
    echo "unknown command $command" >&2
    exit 2
    ;;
esac
