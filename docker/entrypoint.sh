#!/usr/bin/env bash
# Turns the container's environment into sonarlint-headless options.
# Arguments given to the container (compose "command:") are appended, so any option can still be passed directly.
set -euo pipefail

args=(--home /data)

projects="${SONARLINT_PROJECTS:-}"
# SONARLINT_PROJECTS: <path>[=<projectKey>] entries separated by commas or newlines.
while IFS= read -r entry; do
  entry="$(printf '%s' "$entry" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')"
  if [[ -n "$entry" ]]; then
    args+=(--project "$entry")
  fi
done <<< "${projects//,/$'\n'}"

if [[ -n "${SONARQUBE_URL:-}" ]]; then
  args+=(--server-url "$SONARQUBE_URL")
fi
# Same variable as the MCP server; the host reads the token from the environment, never from the command line.
if [[ -n "${SONARQUBE_TOKEN:-}" ]]; then
  args+=(--token-env SONARQUBE_TOKEN)
fi
if [[ -n "${SONARLINT_TRUST_STORE:-}" ]]; then
  args+=(--trust-store "$SONARLINT_TRUST_STORE" --trust-store-type "${SONARLINT_TRUST_STORE_TYPE:-PKCS12}")
  if [[ -n "${SONARLINT_TRUST_STORE_PASSWORD:-}" ]]; then
    args+=(--trust-store-password-env SONARLINT_TRUST_STORE_PASSWORD)
  fi
fi
if [[ -n "${SONARLINT_LOG_LEVEL:-}" ]]; then
  args+=(--log-level "$SONARLINT_LOG_LEVEL")
fi
if [[ -x /usr/local/bin/node ]]; then
  args+=(--node /usr/local/bin/node)
fi

exec /opt/sonarlint-headless/bin/sonarlint-headless "${args[@]}" "$@"
