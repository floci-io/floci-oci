#!/usr/bin/env bats

setup_file() {
    load 'test_helper/common-setup'
    _common_setup
    create_test_network "$BATS_FILE_TMPDIR"
    unique_name cli-cache > "$BATS_FILE_TMPDIR/cluster_name"
}

setup() {
    load 'test_helper/common-setup'
    _common_setup
    CLUSTER_NAME="$(cat "$BATS_FILE_TMPDIR/cluster_name")"
    if [ -f "$BATS_FILE_TMPDIR/cluster_id" ]; then CLUSTER_ID="$(cat "$BATS_FILE_TMPDIR/cluster_id")"; fi
}

teardown_file() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -f "$BATS_FILE_TMPDIR/cluster_id" ]; then
        oci_json redis redis-cluster redis-cluster delete --redis-cluster-id "$(cat "$BATS_FILE_TMPDIR/cluster_id")" \
            --force --wait-for-state SUCCEEDED > /dev/null 2>&1 || true
    fi
    delete_test_network "$BATS_FILE_TMPDIR"
}

@test "redis: create waits for the work request to succeed" {
    # oci_json: --wait-for-state prints its progress on stderr, which oci_cmd folds into the JSON.
    run oci_json redis redis-cluster redis-cluster create --compartment-id "$TENANCY" \
        --display-name "$CLUSTER_NAME" --node-count 1 --node-memory-in-gbs 2 \
        --software-version VALKEY_8_1 --subnet-id "$(cat "$BATS_FILE_TMPDIR/subnet_id")" \
        --wait-for-state SUCCEEDED --wait-for-state FAILED --max-wait-seconds 300 --wait-interval-seconds 2
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.status')" = "SUCCEEDED" ]
    # Saved before the other checks, so teardown_file deletes the cluster even when one fails.
    json_get '.data.resources[0].identifier' > "$BATS_FILE_TMPDIR/cluster_id"
    [[ "$(json_get '.data.resources[0].identifier')" == ocid1.rediscluster.* ]]
    [ "$(json_get '.data.resources[0]."action-type"')" = "CREATED" ]
}

@test "redis: the cluster is ACTIVE with a primary endpoint" {
    run oci_cmd redis redis-cluster redis-cluster get --redis-cluster-id "$CLUSTER_ID"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data."lifecycle-state"')" = "ACTIVE" ]
    [ "$(json_get '.data."display-name"')" = "$CLUSTER_NAME" ]
    [ "$(json_get '.data."software-version"')" = "VALKEY_8_1" ]
    [ -n "$(json_get '.data."primary-fqdn"')" ]
    [ "$(json_get '.data."node-collection".items | length')" = "1" ]
}

@test "redis: list and nodes resolve the cluster" {
    run oci_cmd redis redis-cluster redis-cluster-summary list-redis-clusters --compartment-id "$TENANCY" \
        --display-name "$CLUSTER_NAME"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.items[0].id')" = "$CLUSTER_ID" ]

    run oci_cmd redis redis-cluster node-summary list-redis-cluster-nodes --redis-cluster-id "$CLUSTER_ID"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.items[0]."redis-cluster-id"')" = "$CLUSTER_ID" ]
}

@test "redis: delete removes the cluster" {
    run oci_json redis redis-cluster redis-cluster delete --redis-cluster-id "$CLUSTER_ID" --force \
        --wait-for-state SUCCEEDED --wait-for-state FAILED --max-wait-seconds 300 --wait-interval-seconds 2
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.status')" = "SUCCEEDED" ]
    rm -f "$BATS_FILE_TMPDIR/cluster_id"

    run oci_cmd redis redis-cluster redis-cluster get --redis-cluster-id "$CLUSTER_ID"
    [ "$status" -ne 0 ]
    [[ "$output" == *"NotAuthorizedOrNotFound"* ]]
}
