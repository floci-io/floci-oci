#!/bin/sh
# Container entrypoint: waits for the emulator, runs the bats suite, and writes
# JUnit XML to /results (the CI contract).
set -eu

ENDPOINT="${FLOCI_OCI_ENDPOINT:-http://floci-oci:4599}"
export FLOCI_OCI_ENDPOINT="$ENDPOINT"

echo "Waiting for emulator at $ENDPOINT ..."
i=0
until curl -sf "$ENDPOINT/health" > /dev/null 2>&1; do
    i=$((i + 1))
    [ "$i" -gt 60 ] && echo "emulator did not become ready" && exit 1
    sleep 1
done

# The strict leg mounts the key the emulator trusts and names it in FLOCI_OCI_KEY_FILE;
# the baked config signs with a throwaway key, so write one that signs with this key.
if [ -n "${FLOCI_OCI_KEY_FILE:-}" ]; then
    sh gen-oci-cli-config.sh /tmp/oci-strict "$FLOCI_OCI_KEY_FILE"
    export OCI_CLI_CONFIG_FILE=/tmp/oci-strict/config
fi

# BATS_TESTS narrows the run to some files (space-separated, relative to the suite).
mkdir -p /results
# shellcheck disable=SC2086
bats --report-formatter junit --output /results ${BATS_TESTS:-test/}
