#!/usr/bin/env bats

setup_file() {
    load 'test_helper/common-setup'
    _common_setup
    create_test_network "$BATS_FILE_TMPDIR"
    unique_name cli-lb > "$BATS_FILE_TMPDIR/lb_name"
}

setup() {
    load 'test_helper/common-setup'
    _common_setup
    LB_NAME="$(cat "$BATS_FILE_TMPDIR/lb_name")"
    if [ -f "$BATS_FILE_TMPDIR/lb_id" ]; then LB_ID="$(cat "$BATS_FILE_TMPDIR/lb_id")"; fi
}

teardown_file() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -f "$BATS_FILE_TMPDIR/lb_id" ]; then
        oci_json lb load-balancer delete --load-balancer-id "$(cat "$BATS_FILE_TMPDIR/lb_id")" --force > /dev/null 2>&1 || true
    fi
    delete_test_network "$BATS_FILE_TMPDIR"
}

@test "lb: shapes, policies and protocols are listed" {
    run oci_cmd lb shape list --compartment-id "$TENANCY"
    [ "$status" -eq 0 ]
    [ "$(json_get '[.data[].name] | index("flexible") != null')" = "true" ]

    run oci_cmd lb policy list --compartment-id "$TENANCY"
    [ "$status" -eq 0 ]
    [ "$(json_get '[.data[].name] | index("ROUND_ROBIN") != null')" = "true" ]

    run oci_cmd lb protocol list --compartment-id "$TENANCY"
    [ "$status" -eq 0 ]
    [ "$(json_get '[.data[].name] | index("HTTP") != null')" = "true" ]
}

@test "lb: create waits on the work request and returns the load balancer" {
    output="$(oci_json lb load-balancer create --compartment-id "$TENANCY" --display-name "$LB_NAME" \
        --shape-name flexible --shape-details '{"minimumBandwidthInMbps":10,"maximumBandwidthInMbps":100}' \
        --subnet-ids "[\"$(cat "$BATS_FILE_TMPDIR/subnet_id")\"]" --wait-for-state SUCCEEDED)"
    # Saved before any check, so teardown_file deletes the load balancer even when one fails.
    json_get '.data.id' > "$BATS_FILE_TMPDIR/lb_id"
    [[ "$(json_get '.data.id')" == ocid1.loadbalancer.* ]]
    [ "$(json_get '.data."lifecycle-state"')" = "ACTIVE" ]
    [ "$(json_get '.data."shape-name"')" = "flexible" ]
}

@test "lb: backend set, backend and listener" {
    output="$(oci_json lb backend-set create --load-balancer-id "$LB_ID" --name web --policy ROUND_ROBIN \
        --health-checker-protocol HTTP --health-checker-url-path /health --wait-for-state SUCCEEDED)"
    [ "$(json_get '.data."lifecycle-state"')" = "SUCCEEDED" ]

    output="$(oci_json lb backend create --load-balancer-id "$LB_ID" --backend-set-name web \
        --ip-address 10.0.0.3 --port 8080 --wait-for-state SUCCEEDED)"
    [ "$(json_get '.data."lifecycle-state"')" = "SUCCEEDED" ]

    output="$(oci_json lb listener create --load-balancer-id "$LB_ID" --name http \
        --default-backend-set-name web --port 80 --protocol HTTP --wait-for-state SUCCEEDED)"
    [ "$(json_get '.data."lifecycle-state"')" = "SUCCEEDED" ]

    run oci_cmd lb backend get --load-balancer-id "$LB_ID" --backend-set-name web --backend-name 10.0.0.3:8080
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.name')" = "10.0.0.3:8080" ]

    run oci_cmd lb load-balancer get --load-balancer-id "$LB_ID"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.listeners.http.port')" = "80" ]
    [ "$(json_get '.data."backend-sets".web."health-checker"."url-path"')" = "/health" ]
}

@test "lb: list resolves the load balancer" {
    run oci_cmd lb load-balancer list --compartment-id "$TENANCY" --display-name "$LB_NAME"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data[0].id')" = "$LB_ID" ]
}

@test "lb: delete leaves the load balancer DELETED" {
    run oci_cmd lb load-balancer delete --load-balancer-id "$LB_ID" --force
    [ "$status" -eq 0 ]
    run oci_cmd lb load-balancer get --load-balancer-id "$LB_ID"
    [ "$(json_get '.data."lifecycle-state"')" = "DELETED" ]
    rm -f "$BATS_FILE_TMPDIR/lb_id"
}

@test "lb: an unknown load balancer is NotAuthorizedOrNotFound" {
    run oci_cmd lb load-balancer get --load-balancer-id ocid1.loadbalancer.oc1.iad.missing
    [ "$status" -ne 0 ]
    [[ "$output" == *"NotAuthorizedOrNotFound"* ]]
}
