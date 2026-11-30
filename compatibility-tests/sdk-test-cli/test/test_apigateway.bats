#!/usr/bin/env bats

setup_file() {
    load 'test_helper/common-setup'
    _common_setup
    create_test_network "$BATS_FILE_TMPDIR"
}

setup() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -f "$BATS_FILE_TMPDIR/gateway_id" ]; then GATEWAY_ID="$(cat "$BATS_FILE_TMPDIR/gateway_id")"; fi
    if [ -f "$BATS_FILE_TMPDIR/deployment_id" ]; then DEPLOYMENT_ID="$(cat "$BATS_FILE_TMPDIR/deployment_id")"; fi
}

teardown_file() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -f "$BATS_FILE_TMPDIR/deployment_id" ]; then
        oci_json api-gateway deployment delete --deployment-id "$(cat "$BATS_FILE_TMPDIR/deployment_id")" --force > /dev/null 2>&1 || true
    fi
    if [ -f "$BATS_FILE_TMPDIR/gateway_id" ]; then
        oci_json api-gateway gateway delete --gateway-id "$(cat "$BATS_FILE_TMPDIR/gateway_id")" --force > /dev/null 2>&1 || true
    fi
    delete_test_network "$BATS_FILE_TMPDIR"
}

@test "api-gateway: create a gateway and wait for its work request" {
    run oci_json api-gateway gateway create --compartment-id "$TENANCY" --endpoint-type PUBLIC \
        --subnet-id "$(cat "$BATS_FILE_TMPDIR/subnet_id")" --display-name cli-compat-gateway \
        --wait-for-state SUCCEEDED --wait-interval-seconds 1
    [ "$status" -eq 0 ]
    # The waiter prints the work request; its resource names the gateway.
    [ "$(json_get '.data.status')" = "SUCCEEDED" ]
    json_get '.data.resources[] | select(."entity-type" == "gateway") | .identifier' > "$BATS_FILE_TMPDIR/gateway_id"
    [[ "$(cat "$BATS_FILE_TMPDIR/gateway_id")" == ocid1.apigateway.* ]]
}

@test "api-gateway: get and list the gateway" {
    run oci_cmd api-gateway gateway get --gateway-id "$GATEWAY_ID"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data."lifecycle-state"')" = "ACTIVE" ]
    [[ "$(json_get '.data.hostname')" == *.apigateway.us-ashburn-1.oci.localhost.floci.io ]]
    json_get '.data.hostname' > "$BATS_FILE_TMPDIR/hostname"

    run oci_cmd api-gateway gateway list --compartment-id "$TENANCY" --display-name cli-compat-gateway
    [ "$status" -eq 0 ]
    [ "$(json_get '[.data.items[].id] | index("'"$GATEWAY_ID"'") != null')" = "true" ]
}

@test "api-gateway: create a deployment with a stock response route" {
    cat > "$BATS_FILE_TMPDIR/spec.json" <<'JSON'
{"routes": [{"path": "/hello", "methods": ["GET"],
  "backend": {"type": "STOCK_RESPONSE_BACKEND", "status": 200, "body": "hello from the cli"}}]}
JSON
    run oci_json api-gateway deployment create --compartment-id "$TENANCY" --gateway-id "$GATEWAY_ID" \
        --path-prefix /cli --specification "file://$BATS_FILE_TMPDIR/spec.json" \
        --wait-for-state SUCCEEDED --wait-interval-seconds 1
    [ "$status" -eq 0 ]
    json_get '.data.resources[] | select(."entity-type" == "deployment") | .identifier' > "$BATS_FILE_TMPDIR/deployment_id"
    [[ "$(cat "$BATS_FILE_TMPDIR/deployment_id")" == ocid1.apideployment.* ]]
}

@test "api-gateway: the deployment answers on the gateway hostname" {
    run oci_cmd api-gateway deployment get --deployment-id "$DEPLOYMENT_ID"
    [ "$status" -eq 0 ]
    [[ "$(json_get '.data.endpoint')" == *"$(cat "$BATS_FILE_TMPDIR/hostname")"*/cli ]]
    [ "$(json_get '.data.specification.routes[0].backend.type')" = "STOCK_RESPONSE_BACKEND" ]

    run curl -sf -H "Host: $(cat "$BATS_FILE_TMPDIR/hostname")" "$ENDPOINT/cli/hello"
    [ "$status" -eq 0 ]
    [ "$output" = "hello from the cli" ]
}

@test "api-gateway: a gateway with deployments cannot be deleted" {
    run oci_cmd api-gateway gateway delete --gateway-id "$GATEWAY_ID" --force
    [ "$status" -ne 0 ]
    [[ "$output" == *"Conflict"* ]]
}

@test "api-gateway: delete the deployment, then the gateway" {
    run oci_cmd api-gateway deployment delete --deployment-id "$DEPLOYMENT_ID" --force
    [ "$status" -eq 0 ]
    rm -f "$BATS_FILE_TMPDIR/deployment_id"

    run oci_cmd api-gateway gateway delete --gateway-id "$GATEWAY_ID" --force
    [ "$status" -eq 0 ]
    rm -f "$BATS_FILE_TMPDIR/gateway_id"

    run oci_cmd api-gateway gateway get --gateway-id "$GATEWAY_ID"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data."lifecycle-state"')" = "DELETED" ]
}
