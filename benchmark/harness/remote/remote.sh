#!/usr/bin/env bash
# Local side of the change 104 session: sync the working tree to the instance, provision it, start
# the session in tmux, watch it, and copy the results back.
#
#   remote.sh <user@host> <key file> sync         copy the repository (no .git, caches, builds, ladybug/)
#   remote.sh <user@host> <key file> provision    install the packages and the pinned JDK
#   remote.sh <user@host> <key file> start        start (or resume) session.py inside tmux
#   remote.sh <user@host> <key file> status       print the session state and the log tail
#   remote.sh <user@host> <key file> fetch <dir>  copy the results directory into <dir>
#
# The session keeps running when the connection drops; `start` again resumes it.
set -euo pipefail

if [ $# -lt 3 ]; then
  sed -n '2,12p' "$0"
  exit 2
fi
host="$1"
key="$2"
command="$3"
repo="$(cd "$(dirname "$0")/../../.." && pwd)"
remote_repo="ladybug4j"
remote_results="session-104"
known_hosts="${TMPDIR:-/tmp}/known_hosts_session_104"
ssh_options=(-i "$key" -o UserKnownHostsFile="$known_hosts" -o StrictHostKeyChecking=accept-new
  -o ConnectTimeout=20 -o ServerAliveInterval=30 -o BatchMode=yes)
remote() { timeout 120 ssh "${ssh_options[@]}" "$host" "$@"; }

case "$command" in
  sync)
    timeout 1800 rsync -az --delete -e "ssh ${ssh_options[*]}" \
      --exclude=/.git --exclude=/.build-cache --exclude=build/ --exclude=/ladybug/ \
      --exclude=.gradle/ --exclude=/.agents-memory/ --exclude=/.agents --exclude=/.claude \
      --exclude=/.claude-container --exclude=/.dsh --exclude=/.agent-shell --exclude=/.lb4j-logs \
      --exclude='*.lbdb' --exclude=__pycache__/ --exclude=.venv/ --exclude=agent-key.pem \
      --exclude='/aws-session-key*' \
      "$repo/" "$host:$remote_repo/"
    head="$(git -C "$repo" rev-parse HEAD 2>/dev/null || echo unknown)"
    changes="$(git -C "$repo" status --porcelain 2>/dev/null | wc -l)"
    printf '{"synced": "%s", "head": "%s", "uncommittedPaths": %s}\n' \
      "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$head" "$changes" | remote "cat > session-sync.json"
    ;;
  provision)
    remote "bash -s" < "$repo/benchmark/harness/remote/provision.sh"
    ;;
  start)
    remote "tmux has-session -t session-104 2>/dev/null && echo 'already running' && exit 0;
      tmux new-session -d -s session-104 \
        'cd ~/$remote_repo && python3 benchmark/harness/remote/session.py --results ~/$remote_results >> ~/$remote_results.console 2>&1'
      echo started"
    ;;
  status)
    remote "cat ~/$remote_results/state.json 2>/dev/null; tail -n 20 ~/$remote_results/session.log 2>/dev/null;
      tmux has-session -t session-104 2>/dev/null && echo 'tmux: running' || echo 'tmux: not running'"
    ;;
  fetch)
    [ $# -eq 4 ] || { echo "fetch needs a destination directory" >&2; exit 2; }
    mkdir -p "$4"
    timeout 3600 rsync -az -e "ssh ${ssh_options[*]}" "$host:$remote_results/" "$4/"
    timeout 600 rsync -az -e "ssh ${ssh_options[*]}" "$host:$remote_results.console" "$4/" || true
    ;;
  *)
    echo "unknown command $command" >&2
    exit 2
    ;;
esac
