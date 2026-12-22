#!/bin/sh
# SSH helper for the 2019 Civic HU (Dropbear on port 2222, key-only auth).
# Inspired by clarity/hooks/sshadb.sh in JamesL787/honda_headunit.
#
# Usage:
#   HU_HOST=<ip-or-civic-hu> ./sshadb.sh shell [command...]
#   HU_HOST=<ip-or-civic-hu> ./sshadb.sh push <local> <remote>
set -eu

HOST="${HU_HOST:-civic-hu}"
PORT="${HU_PORT:-2222}"
USER="${HU_USER:-root}"
KEY="${SSH_KEY:-$HOME/.ssh/civic_hu_ed25519}"

SSH_OPTS="-p $PORT -i $KEY -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=8"

CMD="${1:-shell}"
shift || true

case "$CMD" in
  shell)
    if [ "$#" -gt 0 ]; then
      # shellcheck disable=SC2086
      exec ssh $SSH_OPTS "$USER@$HOST" "$@"
    else
      # shellcheck disable=SC2086
      exec ssh $SSH_OPTS "$USER@$HOST"
    fi
    ;;
  push)
    [ "$#" -eq 2 ] || { echo "Usage: HU_HOST=<host> $0 push <local> <remote>" >&2; exit 1; }
    LOCAL="$1"
    REMOTE="$2"
    [ -f "$LOCAL" ] || { echo "ERROR: local file not found: $LOCAL" >&2; exit 1; }
    # Stream over SSH so we do not require scp/sftp-server on the HU.
    # shellcheck disable=SC2086
    ssh $SSH_OPTS "$USER@$HOST" "cat > '$REMOTE'" < "$LOCAL"
    ;;
  *)
    echo "Usage: HU_HOST=<host> $0 {shell [cmd...]|push <local> <remote>}" >&2
    exit 1
    ;;
esac
