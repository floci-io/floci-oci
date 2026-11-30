#!/usr/bin/env bats

setup_file() {
    load 'test_helper/common-setup'
    _common_setup
    create_test_network "$BATS_FILE_TMPDIR"
    unique_name cli-vm > "$BATS_FILE_TMPDIR/vm_name"
    echo "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHf1oCi6xaRyEY4sgbTVdgDkPVYvpOOUW4Ne4QGbVD5l cli" > "$BATS_FILE_TMPDIR/key.pub"
    printf '#!/bin/sh\necho from-cli > /tmp/floci-cli-marker\n' > "$BATS_FILE_TMPDIR/init.sh"
}

setup() {
    load 'test_helper/common-setup'
    _common_setup
    VM_NAME="$(cat "$BATS_FILE_TMPDIR/vm_name")"
    if [ -f "$BATS_FILE_TMPDIR/vm_id" ]; then VM_ID="$(cat "$BATS_FILE_TMPDIR/vm_id")"; fi
}

teardown_file() {
    load 'test_helper/common-setup'
    _common_setup
    if [ -f "$BATS_FILE_TMPDIR/vm_id" ]; then
        oci_json compute instance terminate --instance-id "$(cat "$BATS_FILE_TMPDIR/vm_id")" --force > /dev/null 2>&1 || true
    fi
}

@test "compute: images and shapes are listed" {
    run oci_cmd compute image list --compartment-id "$TENANCY" --operating-system "Oracle Linux" \
        --operating-system-version 9
    [ "$status" -eq 0 ]
    [ "$(json_get '.data | length')" = "1" ]
    json_get '.data[0].id' > "$BATS_FILE_TMPDIR/image_id"

    run oci_cmd compute shape list --compartment-id "$TENANCY"
    [ "$status" -eq 0 ]
    [ "$(json_get '[.data[].shape] | index("VM.Standard.E4.Flex") != null')" = "true" ]
}

@test "compute: launch with an SSH key file and a user data file" {
    local ad
    ad="$(oci_json iam availability-domain list --compartment-id "$TENANCY" | jq -r '.data[0].name')"
    run oci_cmd compute instance launch --compartment-id "$TENANCY" --display-name "$VM_NAME" \
        --availability-domain "$ad" --shape VM.Standard.E4.Flex \
        --shape-config '{"ocpus":1,"memoryInGBs":2}' \
        --image-id "$(cat "$BATS_FILE_TMPDIR/image_id")" \
        --subnet-id "$(cat "$BATS_FILE_TMPDIR/subnet_id")" --assign-public-ip false \
        --ssh-authorized-keys-file "$BATS_FILE_TMPDIR/key.pub" \
        --user-data-file "$BATS_FILE_TMPDIR/init.sh"
    [ "$status" -eq 0 ]
    json_get '.data.id' > "$BATS_FILE_TMPDIR/vm_id"
    [[ "$(cat "$BATS_FILE_TMPDIR/vm_id")" == ocid1.instance.* ]]
    [[ "$(json_get '.data.metadata.ssh_authorized_keys')" == ssh-ed25519* ]]
    [ "$(json_get '.data.metadata.user_data' | base64 -d | head -1)" = "#!/bin/sh" ]
}

@test "compute: the instance becomes RUNNING with an attached primary VNIC" {
    wait_for_state RUNNING '.data."lifecycle-state"' 600 compute instance get --instance-id "$VM_ID"

    run oci_cmd compute instance list-vnics --instance-id "$VM_ID"
    [ "$status" -eq 0 ]
    [ "$(json_get '.data[0]."is-primary"')" = "true" ]
    [ -n "$(json_get '.data[0]."private-ip"')" ]
}

@test "compute: stop and start the instance" {
    run oci_cmd compute instance action --instance-id "$VM_ID" --action STOP
    [ "$status" -eq 0 ]
    wait_for_state STOPPED '.data."lifecycle-state"' 120 compute instance get --instance-id "$VM_ID"

    run oci_cmd compute instance action --instance-id "$VM_ID" --action START
    [ "$status" -eq 0 ]
    wait_for_state RUNNING '.data."lifecycle-state"' 120 compute instance get --instance-id "$VM_ID"
}

@test "compute: terminate leaves the instance TERMINATED" {
    run oci_cmd compute instance terminate --instance-id "$VM_ID" --force
    [ "$status" -eq 0 ]
    wait_for_state TERMINATED '.data."lifecycle-state"' 120 compute instance get --instance-id "$VM_ID"
}
