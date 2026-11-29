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

# The provider builds its core WorkRequestClient outside CLIENT_HOST_OVERRIDES, so the
# Autonomous Database work-request waits always go to https://iaas.us-ashburn-1.oraclecloud.com
# (provider_clients.go, CreateSDKClients). Answer that host inside this container: a hosts entry
# to loopback, socat terminating TLS on 443 and forwarding to the emulator, and the provider's
# custom_cert_location setting pointed at the certificate socat serves.
EMULATOR_HOSTPORT="${ENDPOINT#*://}"
EMULATOR_HOSTPORT="${EMULATOR_HOSTPORT%%/*}"
case "$EMULATOR_HOSTPORT" in
    *:*) ;;
    *) EMULATOR_HOSTPORT="$EMULATOR_HOSTPORT:80" ;;
esac
echo "127.0.0.1 iaas.us-ashburn-1.oraclecloud.com" >> /etc/hosts
socat "OPENSSL-LISTEN:443,fork,reuseaddr,cert=/suite/iaas-cert.pem,key=/suite/iaas-key.pem,verify=0" \
    "TCP:$EMULATOR_HOSTPORT" &
export TF_VAR_custom_cert_location=/suite/iaas-cert.pem

i=0
until curl -sf --cacert /suite/iaas-cert.pem https://iaas.us-ashburn-1.oraclecloud.com/health > /dev/null 2>&1; do
    i=$((i + 1))
    [ "$i" -gt 30 ] && echo "the in-container IaaS endpoint did not come up" && exit 1
    sleep 1
done

mkdir -p /results
bats --report-formatter junit --output /results test/
