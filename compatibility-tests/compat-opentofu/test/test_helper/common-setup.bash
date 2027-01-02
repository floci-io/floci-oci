#!/usr/bin/env bash

# Shared setup for the IaC compatibility suites. TF_BIN is "terraform" or "tofu".

_common_setup() {
    TF_BIN="${TF_BIN:-terraform}"
    ENDPOINT="${FLOCI_OCI_ENDPOINT:-http://localhost:4599}"
    export TENANCY="ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000"

    # Route every SDK client the suite touches at the emulator.
    export TF_VAR_CLIENT_HOST_OVERRIDES="oci_identity.IdentityClient=${ENDPOINT};oci_object_storage.ObjectStorageClient=${ENDPOINT};oci_queue.QueueAdminClient=${ENDPOINT};oci_kms.KmsVaultClient=${ENDPOINT};oci_vault.VaultsClient=${ENDPOINT};oci_secrets.SecretsClient=${ENDPOINT};oci_streaming.StreamAdminClient=${ENDPOINT};oci_functions.FunctionsManagementClient=${ENDPOINT};oci_containerengine.ContainerEngineClient=${ENDPOINT};oci_tenantmanagercontrolplane.OrganizationClient=${ENDPOINT};oci_tenantmanagercontrolplane.LinkClient=${ENDPOINT};oci_tenantmanagercontrolplane.WorkRequestClient=${ENDPOINT};oci_psql.PostgresqlClient=${ENDPOINT};oci_artifacts.ArtifactsClient=${ENDPOINT};oci_core.VirtualNetworkClient=${ENDPOINT};oci_events.EventsClient=${ENDPOINT};oci_ons.NotificationControlPlaneClient=${ENDPOINT};oci_ons.NotificationDataPlaneClient=${ENDPOINT};oci_monitoring.MonitoringClient=${ENDPOINT};oci_logging.LoggingManagementClient=${ENDPOINT};oci_nosql.NosqlClient=${ENDPOINT};oci_dns.DnsClient=${ENDPOINT};oci_mysql.DbSystemClient=${ENDPOINT};oci_mysql.DbBackupsClient=${ENDPOINT};oci_mysql.MysqlaasClient=${ENDPOINT};oci_mysql.WorkRequestsClient=${ENDPOINT};oci_container_instances.ContainerInstanceClient=${ENDPOINT};oci_database.DatabaseClient=${ENDPOINT};oci_redis.RedisClusterClient=${ENDPOINT};oci_apigateway.GatewayClient=${ENDPOINT};oci_apigateway.DeploymentClient=${ENDPOINT};oci_apigateway.WorkRequestsClient=${ENDPOINT};oci_load_balancer.LoadBalancerClient=${ENDPOINT};oci_network_load_balancer.NetworkLoadBalancerClient=${ENDPOINT};oci_core.ComputeClient=${ENDPOINT};oci_core.BlockstorageClient=${ENDPOINT};oci_recovery.DatabaseRecoveryClient=${ENDPOINT};oci_sch.ServiceConnectorClient=${ENDPOINT};oci_integration.IntegrationInstanceClient=${ENDPOINT}"

    # The provider needs a parseable API key; the emulator never verifies the signature.
    if [ ! -f "$BATS_TEST_DIRNAME/../test_key.pem" ]; then
        openssl genrsa -out "$BATS_TEST_DIRNAME/../test_key.pem" 2048 2>/dev/null
    fi

    cd "$BATS_TEST_DIRNAME/.."
}
