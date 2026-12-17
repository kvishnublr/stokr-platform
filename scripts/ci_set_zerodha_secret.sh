#!/bin/bash
# ci_set_zerodha_secret.sh (mode setzerodhasecret): installs a NEW Zerodha API secret on the server. The value comes
# from the GitHub Actions secret NEW_ZERODHA_API_SECRET (masked by GitHub), goes over SSH stdin (never a command line)
# and is written by scripts/set_zerodha_secret_remote.py. Nothing about the value is printed.
set -euo pipefail
DEPLOY_HOST="${DEPLOY_HOST:?DEPLOY_HOST not set}"
DEPLOY_USER="${DEPLOY_USER:-root}"
[ -n "${NEW_ZERODHA_API_SECRET:-}" ] || { echo "Add the repository secret NEW_ZERODHA_API_SECRET first (Settings > Secrets and variables > Actions)."; exit 1; }
[[ "$NEW_ZERODHA_API_SECRET" =~ ^[A-Za-z0-9]{16,64}$ ]] || { echo "NEW_ZERODHA_API_SECRET does not look like a Kite API secret"; exit 1; }
SSH_KEY="$HOME/.ssh/github_actions_deploy"
OPTS="-i $SSH_KEY -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no"
scp $OPTS scripts/set_zerodha_secret_remote.py "${DEPLOY_USER}@${DEPLOY_HOST}:/root/set_zerodha_secret_remote.py"
printf '%s' "$NEW_ZERODHA_API_SECRET" | ssh $OPTS "${DEPLOY_USER}@${DEPLOY_HOST}" "python3 /root/set_zerodha_secret_remote.py; rc=\$?; rm -f /root/set_zerodha_secret_remote.py; exit \$rc"
