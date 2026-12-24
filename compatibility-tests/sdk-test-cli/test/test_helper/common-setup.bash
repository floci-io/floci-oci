#!/usr/bin/env bash

# Shared setup for the OCI CLI compatibility suite.

_common_setup() {
    ENDPOINT="${FLOCI_OCI_ENDPOINT:-http://localhost:4599}"
    SUITE_DIR="$(cd "$BATS_TEST_DIRNAME/.." && pwd)"
    export TENANCY="ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000"
    export NAMESPACE="floci-local"
    export OCI_CLI_CONFIG_FILE="${OCI_CLI_CONFIG_FILE:-$SUITE_DIR/.oci/config}"
    export OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True

    # The Docker image bakes the config at build time; host-local runs
    # (make test-cli-compat) generate it lazily on first use.
    if [ ! -f "$OCI_CLI_CONFIG_FILE" ]; then
        sh "$SUITE_DIR/gen-oci-cli-config.sh" "$(dirname "$OCI_CLI_CONFIG_FILE")" > /dev/null
    fi
}

# The longest a CLI command may take. The CLI's own --wait-for-state gives up only after 20 minutes,
# the whole CI job. BATS_TEST_TIMEOUT does not help: bats kills the test's direct children, and
# what `run` and $(...) started lives on and keeps bats waiting.
OCI_COMMAND_LIMIT=330

# oci_limited <oci args...>: the CLI against the emulator, stopped at OCI_COMMAND_LIMIT. macOS has
# no `timeout`, so a host-local run there has no limit.
oci_limited() {
    local limit=()
    if command -v timeout > /dev/null; then limit=(timeout --kill-after=10 "$OCI_COMMAND_LIMIT"); fi
    ${limit[@]+"${limit[@]}"} oci --endpoint "$ENDPOINT" --config-file "$OCI_CLI_CONFIG_FILE" \
        --output json --no-retry --connection-timeout 5 --read-timeout 90 "$@"
}

# For bats `run`: folds stderr into stdout so error-path tests can match the
# service error code in $output. --config-file isolates from ~/.oci/config;
# --endpoint routes every client (and satisfies the CLI's endpoint-required
# gate for kms, streaming and functions-invoke); --no-retry fails fast.
oci_cmd() {
    oci_limited "$@" 2>&1
}

# For command substitution: stderr discarded so stdout stays pure JSON for jq.
oci_json() {
    oci_limited "$@" 2>/dev/null
}

# jq over the last `run` output.
json_get() {
    jq -r "$1" <<< "$output"
}

unique_name() {
    echo "$1-$(date +%s)-$RANDOM"
}

# wait_for_state <expected> <jq-filter> <timeout-seconds> <oci args...>
# Polls `oci_json <args>` until the filtered value equals <expected>. The time each call takes
# counts, and none may run past the deadline.
wait_for_state() {
    local expected="$1" filter="$2" timeout="$3"
    shift 3
    local deadline=$((SECONDS + timeout)) state="" command_limit="$OCI_COMMAND_LIMIT" left
    local OCI_COMMAND_LIMIT
    while left=$((deadline - SECONDS)); [ "$left" -gt 0 ]; do
        OCI_COMMAND_LIMIT=$((left < command_limit ? left : command_limit))
        state="$(oci_json "$@" | jq -r "$filter" 2>/dev/null || true)"
        [ "$state" = "$expected" ] && return 0
        sleep 2
    done
    echo "timed out after ${timeout}s waiting for $expected (last state: $state)" >&2
    return 1
}

# create_test_network <dir>: creates a VCN and a subnet and writes their OCIDs to <dir>/vcn_id
# and <dir>/subnet_id. OKE, Functions and PostgreSQL reject network OCIDs that do not exist.
create_test_network() {
    local dir="$1" vcn_id
    vcn_id="$(oci_json network vcn create --compartment-id "$TENANCY" \
        --display-name "$(unique_name cli-vcn)" --cidr-blocks '["10.0.0.0/16"]' | jq -r '.data.id')"
    [ -n "$vcn_id" ] && [ "$vcn_id" != "null" ] || return 1
    echo "$vcn_id" > "$dir/vcn_id"
    oci_json network subnet create --compartment-id "$TENANCY" --vcn-id "$vcn_id" \
        --display-name "$(unique_name cli-subnet)" --cidr-block "10.0.0.0/24" \
        | jq -r '.data.id' > "$dir/subnet_id"
    [ -s "$dir/subnet_id" ] && [ "$(cat "$dir/subnet_id")" != "null" ]
}

# delete_test_network <dir>: deletes the subnet, then the VCN, that create_test_network wrote to
# <dir>. Call it last in teardown_file, after the resources that use them are deleted.
delete_test_network() {
    local dir="$1"
    if [ -f "$dir/subnet_id" ]; then
        oci_json network subnet delete --subnet-id "$(cat "$dir/subnet_id")" --force > /dev/null 2>&1 || true
    fi
    if [ -f "$dir/vcn_id" ]; then
        oci_json network vcn delete --vcn-id "$(cat "$dir/vcn_id")" --force > /dev/null 2>&1 || true
    fi
}
