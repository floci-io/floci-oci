#!/usr/bin/env bats

# Runs only in the strict leg (make compat-docker-strict), against an emulator with
# signature-verification=strict and require-signature=true: an API key uploaded through
# Identity signs CLI requests that verify, and the same keyId signed with another key is
# 401 NotAuthenticated.

setup_file() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -z "${FLOCI_OCI_KEY_FILE:-}" ]; then
        return
    fi
    local dir="$BATS_FILE_TMPDIR"
    oci_json iam user create --name "$(unique_name cli-strict)" --description "strict signature compat" \
        | jq -r '.data.id' > "$dir/user_id"
    openssl genrsa -out "$dir/uploaded.pem" 2048 2>/dev/null
    openssl rsa -in "$dir/uploaded.pem" -pubout -out "$dir/uploaded.pub" 2>/dev/null
    openssl genrsa -out "$dir/other.pem" 2048 2>/dev/null
    # The CLI prints a warning, which oci_cmd folds into its JSON output, unless the key file carries
    # this trailing label (gen-oci-cli-config.sh adds it too).
    printf 'OCI_API_KEY\n' >> "$dir/uploaded.pem"
    printf 'OCI_API_KEY\n' >> "$dir/other.pem"
    oci_json iam user api-key upload --user-id "$(cat "$dir/user_id")" --key-file "$dir/uploaded.pub" \
        | jq -r '.data.fingerprint' > "$dir/fingerprint"
    write_profile "$dir/uploaded.config" "$dir/uploaded.pem"
    write_profile "$dir/other.config" "$dir/other.pem"
}

# write_profile <config> <key>: a config signing as the uploaded key's user and fingerprint with <key>.
write_profile() {
    local dir="$BATS_FILE_TMPDIR"
    cat > "$1" <<EOF
[DEFAULT]
user=$(cat "$dir/user_id")
fingerprint=$(cat "$dir/fingerprint")
key_file=$2
tenancy=$TENANCY
region=us-ashburn-1
EOF
}

teardown_file() {
    load 'test_helper/common-setup'
    _common_setup
    local dir="$BATS_FILE_TMPDIR"
    if [ -s "$dir/user_id" ]; then
        oci_json iam user api-key delete --user-id "$(cat "$dir/user_id")" \
            --fingerprint "$(cat "$dir/fingerprint")" --force > /dev/null 2>&1 || true
        oci_json iam user delete --user-id "$(cat "$dir/user_id")" --force > /dev/null 2>&1 || true
    fi
}

setup() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -z "${FLOCI_OCI_KEY_FILE:-}" ]; then
        skip "only the strict leg sets FLOCI_OCI_KEY_FILE"
    fi
}

@test "strict: an uploaded API key signs Identity requests" {
    OCI_CLI_CONFIG_FILE="$BATS_FILE_TMPDIR/uploaded.config" run oci_cmd iam user get \
        --user-id "$(cat "$BATS_FILE_TMPDIR/user_id")"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data.id')" = "$(cat "$BATS_FILE_TMPDIR/user_id")" ]
}

@test "strict: an uploaded API key signs an object put and get" {
    local bucket config
    bucket="$(unique_name cli-strict)"
    config="$BATS_FILE_TMPDIR/uploaded.config"
    printf 'signed without its body' > "$BATS_TEST_TMPDIR/body.txt"

    OCI_CLI_CONFIG_FILE="$config" run oci_cmd os bucket create --namespace-name "$NAMESPACE" \
        --compartment-id "$TENANCY" --name "$bucket"
    [ "$status" -eq 0 ]
    OCI_CLI_CONFIG_FILE="$config" run oci_cmd os object put --namespace-name "$NAMESPACE" \
        --bucket-name "$bucket" --name strict.txt --file "$BATS_TEST_TMPDIR/body.txt"
    [ "$status" -eq 0 ]
    OCI_CLI_CONFIG_FILE="$config" run oci_cmd os object get --namespace-name "$NAMESPACE" \
        --bucket-name "$bucket" --name strict.txt --file "$BATS_TEST_TMPDIR/got.txt"
    [ "$status" -eq 0 ]
    [ "$(cat "$BATS_TEST_TMPDIR/got.txt")" = "signed without its body" ]

    OCI_CLI_CONFIG_FILE="$config" oci_json os object delete --namespace-name "$NAMESPACE" \
        --bucket-name "$bucket" --object-name strict.txt --force > /dev/null
    OCI_CLI_CONFIG_FILE="$config" oci_json os bucket delete --namespace-name "$NAMESPACE" \
        --bucket-name "$bucket" --force > /dev/null
}

@test "strict: the uploaded keyId signed with another key is NotAuthenticated" {
    OCI_CLI_CONFIG_FILE="$BATS_FILE_TMPDIR/other.config" run oci_cmd iam user get \
        --user-id "$(cat "$BATS_FILE_TMPDIR/user_id")"
    [ "$status" -ne 0 ]
    [[ "$output" == *'"status": 401'* ]]
    [[ "$output" == *'NotAuthenticated'* ]]
}
