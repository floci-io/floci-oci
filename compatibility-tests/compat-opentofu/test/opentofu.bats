#!/usr/bin/env bats

setup_file() {
    load 'test_helper/common-setup'
    _common_setup
}

setup() {
    load 'test_helper/common-setup'
    _common_setup
}

@test "init downloads the oracle/oci provider (opentofu)" {
    run "$TF_BIN" init -input=false -no-color
    [ "$status" -eq 0 ]
}

@test "apply creates identity and object storage resources" {
    run "$TF_BIN" apply -auto-approve -input=false -no-color
    [ "$status" -eq 0 ]
    [[ "$output" == *"Apply complete! Resources: 84 added"* ]]
}

@test "outputs reflect emulator state" {
    run "$TF_BIN" output -raw namespace
    [ "$status" -eq 0 ]
    [ "$output" = "floci-local" ]

    run "$TF_BIN" output -raw user_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw user_id
    [[ "$output" == ocid1.user.oc1..* ]]

    run "$TF_BIN" output -raw api_key_fingerprint
    [ "$output" = "bf:44:8c:8d:6c:12:10:7b:75:d9:32:50:fc:0a:14:e5" ]

    run "$TF_BIN" output -raw api_keys_listed
    [ "$output" = "1" ]

    run "$TF_BIN" output -raw auth_token_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw auth_tokens_listed
    [ "$output" = "1" ]

    run "$TF_BIN" output -raw object_md5
    [ -n "$output" ]

    run "$TF_BIN" output -raw bucket_versioning
    [ "$output" = "Enabled" ]

    run "$TF_BIN" output -raw object_version_id
    [ -n "$output" ]

    run "$TF_BIN" output -raw queue_messages_endpoint
    [ -n "$output" ]

    run "$TF_BIN" output -raw vault_management_endpoint
    # Host-only by design: the OCI SDKs reject endpoints containing a path, so every
    # vault is served from the single emulator host (see docs/services/kms-vault.md).
    [[ "$output" == http*://* ]]

    run "$TF_BIN" output -raw key_state
    [ "$output" = "ENABLED" ]

    run "$TF_BIN" output -raw stream_messages_endpoint
    [ -n "$output" ]

    run "$TF_BIN" output -raw stream_pool_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw pool_stream_compartment
    [ "$output" = "true" ]

    run "$TF_BIN" output -raw organizations_read
    [ "$output" = "1" ]

    run "$TF_BIN" output -raw db_system_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw db_system_port
    [ "$output" -gt 0 ]

    run "$TF_BIN" output -raw cluster_type
    [ "$output" = "ENHANCED_CLUSTER" ]

    run "$TF_BIN" output -raw vcn_domain_name
    [ "$output" = "tfcompat.oraclevcn.com" ]

    run "$TF_BIN" output -raw api_subnet_domain_name
    [ "$output" = "api.tfcompat.oraclevcn.com" ]

    run "$TF_BIN" output -raw drg_attachment_state
    [ "$output" = "ATTACHED" ]

    run "$TF_BIN" output -raw drg_attachments_listed
    [ "$output" = "1" ]

    run "$TF_BIN" output -raw container_repository_namespace
    [ "$output" = "floci-local" ]

    run "$TF_BIN" output -raw rule_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw topic_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw subscription_state
    [ "$output" = "PENDING" ]

    run "$TF_BIN" output -raw alarm_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw log_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw dns_zone_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw dns_cname_rdata
    [[ "$output" == "www.tf-compat-global.example"* ]]

    run "$TF_BIN" output -raw dns_resolver_vcn
    [[ "$output" == ocid1.vcn.* ]]

    run "$TF_BIN" output -raw db_system_ca_certificate
    [[ "$output" == "-----BEGIN CERTIFICATE-----"* ]]

    run "$TF_BIN" output -raw configuration_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw configuration_shape
    [ "$output" = "VM.Standard.E4.Flex" ]

    run "$TF_BIN" output -raw backup_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw backup_source_type
    [ "$output" = "MANUAL" ]

    run "$TF_BIN" output -raw nosql_table_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw nosql_index_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw nosql_tables_listed
    [ "$output" = "1" ]

    run "$TF_BIN" output -raw mysql_db_system_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw mysql_db_system_port
    [ "$output" -gt 0 ]

    run "$TF_BIN" output -raw mysql_shape_cpu_core_count
    [ "$output" = "2" ]

    run "$TF_BIN" output -raw mysql_version_families
    [ "$output" = "3" ]

    run "$TF_BIN" output -raw container_instance_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw container_instance_private_ip
    [ -n "$output" ]

    run "$TF_BIN" output -raw container_instance_shape_names
    [[ "$output" == *"CI.Standard.E4.Flex"* ]]

    run "$TF_BIN" output -raw instance_state
    [ "$output" = "RUNNING" ]

    run "$TF_BIN" output -raw instance_private_ip
    [ -n "$output" ]

    run "$TF_BIN" output -raw secondary_vnic_state
    [ "$output" = "ATTACHED" ]

    run "$TF_BIN" output -raw secondary_private_ip_primary
    [ "$output" = "false" ]

    run "$TF_BIN" output -raw instance_private_ip_is_primary
    [ "$output" = "true" ]

    run "$TF_BIN" output -raw compute_shape_names
    [[ "$output" == *"VM.Standard.E4.Flex"* ]]

    run "$TF_BIN" output -raw custom_image_state
    [ "$output" = "AVAILABLE" ]

    run "$TF_BIN" output -raw custom_image_base_matches
    [ "$output" = "true" ]

    run "$TF_BIN" output -raw volume_state
    [ "$output" = "AVAILABLE" ]

    run "$TF_BIN" output -raw volume_attachment_device
    [ "$output" = "/dev/oracleoci/oraclevdb" ]

    run "$TF_BIN" output -raw volume_backup_policy_assigned
    [ "$output" = "true" ]

    run "$TF_BIN" output -raw adb_state
    [ "$output" = "AVAILABLE" ]

    run "$TF_BIN" output -raw adb_high_connection_string
    [[ "$output" == *"tfcompatadb_high.adb.oraclecloud.com"* ]]

    # base64 of a zip starts with UEsDB (PK\x03\x04).
    run "$TF_BIN" output -raw adb_wallet_content
    [[ "$output" == UEsDB* ]]

    run "$TF_BIN" output -raw base_db_system_state
    [ "$output" = "AVAILABLE" ]

    run "$TF_BIN" output -raw base_db_home_version
    [ "$output" = "19.33.0.0.0" ]

    run "$TF_BIN" output -raw base_db_connection_string
    [[ "$output" == tfcompatdb:1521/TFDB_* ]]

    run "$TF_BIN" output -raw base_db_node_hostname
    [ "$output" = "tfcompatdb" ]

    run "$TF_BIN" output -raw base_db_data_guard_roles
    [ "$output" = "PRIMARY,STANDBY" ]

    run "$TF_BIN" output -raw base_db_standby_name
    [ "$output" = "TFDB" ]

    run "$TF_BIN" output -raw redis_cluster_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw redis_cluster_mode
    [ "$output" = "NONSHARDED" ]

    run "$TF_BIN" output -raw redis_cluster_primary_fqdn
    [ -n "$output" ]

    run "$TF_BIN" output -raw apigateway_gateway_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw connector_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw recovery_subnet_state
    [ "$output" = "ACTIVE" ]

    private_subnet="$("$TF_BIN" output -raw private_subnet_id)"
    run "$TF_BIN" output -raw recovery_subnet_first_subnet
    [ "$output" = "$private_subnet" ]

    run "$TF_BIN" output -raw integration_state
    [ "$output" = "ACTIVE" ]

    integration_url="$("$TF_BIN" output -raw integration_url)"
    [[ "$integration_url" == "https://"* ]]
    run "$TF_BIN" output -raw integration_listed_url
    [ "$output" = "$integration_url" ]

    run "$TF_BIN" output -raw apigateway_deployment_endpoint
    [[ "$output" == *".apigateway.us-ashburn-1.oci.localhost.floci.io"*"/tf" ]]
}

@test "the deployment answers on the gateway hostname" {
    hostname="$("$TF_BIN" output -raw apigateway_gateway_hostname)"
    run curl -sf -H "Host: ${hostname}" "${FLOCI_OCI_ENDPOINT:-http://localhost:4599}/tf/hello"
    [ "$status" -eq 0 ]
    [ "$output" = "hello from terraform" ]

    run "$TF_BIN" output -raw lb_rule_set_names
    [ "$output" = "tf_compat_rules" ]

    run "$TF_BIN" output -raw lb_routing_policy_name
    [ "$output" = "tf_compat_routing_policy" ]

    run "$TF_BIN" output -raw lb_path_route_set_name
    [ "$output" = "tf_compat_path_routes" ]

    run "$TF_BIN" output -raw lb_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw lb_backend_name
    [ "$output" = "10.0.1.10:8080" ]

    run "$TF_BIN" output -raw nlb_state
    [ "$output" = "ACTIVE" ]

    run "$TF_BIN" output -raw nlb_backend_name
    [ "$output" = "10.0.1.11:53" ]
}

@test "object content is readable through the plain API" {
    run curl -sf "${FLOCI_OCI_ENDPOINT:-http://localhost:4599}/n/floci-local/b/tf-compat-bucket/o/terraform%2Fhello.txt"
    [ "$status" -eq 0 ]
    [ "$output" = "hello from terraform" ]
}

@test "lifecycle policy is readable through the plain API" {
    run curl -sf "${FLOCI_OCI_ENDPOINT:-http://localhost:4599}/n/floci-local/b/tf-compat-bucket/l"
    [ "$status" -eq 0 ]
    [[ "$output" == *'"name":"tf-compat-delete-tmp"'* ]]
    [[ "$output" == *'"target":"multipart-uploads"'* ]]
}

@test "plan after apply shows no drift" {
    run "$TF_BIN" plan -detailed-exitcode -input=false -no-color
    # Shown only when the test fails: the plan is the only place the drifting attribute is named.
    echo "$output"
    [ "$status" -eq 0 ]
}

@test "destroy removes every resource" {
    run "$TF_BIN" destroy -auto-approve -input=false -no-color
    [ "$status" -eq 0 ]
    [[ "$output" == *"Destroy complete! Resources: 84 destroyed"* ]]

    run curl -s -o /dev/null -w '%{http_code}' \
        "${FLOCI_OCI_ENDPOINT:-http://localhost:4599}/n/floci-local/b/tf-compat-bucket"
    [ "$output" = "404" ]
}
