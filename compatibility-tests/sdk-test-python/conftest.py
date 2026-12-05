"""Shared fixtures for the oci Python SDK compatibility suite.

Builds SDK clients against the floci-oci emulator with a locally generated RSA key and a
placeholder fingerprint: the emulator's default signature-verification=off parses the signature but
never verifies it, so any key works.

The strict leg (make compat-docker-strict) sets FLOCI_OCI_KEY_FILE to a PEM private key and
FLOCI_OCI_KEY_FINGERPRINT to its fingerprint. The emulator lists the public half in
trusted-public-keys, so every client signs with that key and verifies in strict mode, whatever
tenancy it names.
"""

import os
import tempfile

import oci
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa

ENDPOINT = os.environ.get("FLOCI_OCI_ENDPOINT", "http://localhost:4599")
TENANCY = os.environ.get(
    "FLOCI_OCI_TENANCY",
    "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000",
)
NAMESPACE = os.environ.get("FLOCI_OCI_NAMESPACE", "floci-local")
USER = "ocid1.user.oc1..pythoncompatuser0000000000000000000000000000000000000000000"
# The suite's private key file in the strict leg, or None when the emulator verifies nothing.
KEY_FILE = os.environ.get("FLOCI_OCI_KEY_FILE") or None
FINGERPRINT = (
    os.environ["FLOCI_OCI_KEY_FINGERPRINT"] if KEY_FILE else "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
)


def new_private_key():
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def write_private_key(key):
    """Writes an unencrypted PKCS#8 PEM of key to a temporary file and returns its path."""
    pem = key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    key_file = tempfile.NamedTemporaryFile(suffix=".pem", delete=False)
    key_file.write(pem)
    key_file.close()
    return key_file.name


@pytest.fixture(scope="session")
def sdk_config():
    return {
        "user": USER,
        "fingerprint": FINGERPRINT,
        "tenancy": TENANCY,
        "region": "us-ashburn-1",
        "key_file": KEY_FILE or write_private_key(new_private_key()),
    }


@pytest.fixture(scope="session")
def identity(sdk_config):
    return oci.identity.IdentityClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="session")
def object_storage(sdk_config):
    return oci.object_storage.ObjectStorageClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="session")
def network(sdk_config):
    """A VCN and subnet: OKE, Functions and PostgreSQL reject network OCIDs that do not exist."""
    client = oci.core.VirtualNetworkClient(sdk_config, service_endpoint=ENDPOINT)
    vcn = client.create_vcn(
        oci.core.models.CreateVcnDetails(
            compartment_id=TENANCY, display_name="py-compat-vcn", cidr_blocks=["10.0.0.0/16"]
        )
    ).data
    subnet = client.create_subnet(
        oci.core.models.CreateSubnetDetails(
            compartment_id=TENANCY, vcn_id=vcn.id, display_name="py-compat-subnet", cidr_block="10.0.0.0/24"
        )
    ).data
    yield {"vcn_id": vcn.id, "subnet_id": subnet.id}
    client.delete_subnet(subnet.id)
    client.delete_vcn(vcn.id)
