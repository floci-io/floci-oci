"""Strict signature verification validated through the real oci Python SDK.

Runs only in the strict leg (make compat-docker-strict), against an emulator with
signature-verification=strict and require-signature=true: an API key uploaded through Identity
signs oci Python SDK requests that verify, including a PutObject the SDK signs without its body
(enforce_content_headers=False, so only date, (request-target) and host), and the same keyId
signed with another key is 401 NotAuthenticated.
"""

import time

import oci
import pytest
from cryptography.hazmat.primitives import serialization

from conftest import ENDPOINT, KEY_FILE, TENANCY, new_private_key, write_private_key

pytestmark = pytest.mark.skipif(KEY_FILE is None, reason="only the strict leg sets FLOCI_OCI_KEY_FILE")


@pytest.fixture(scope="module")
def uploaded_key(identity):
    user = identity.create_user(
        oci.identity.models.CreateUserDetails(
            compartment_id=TENANCY, name=f"py-strict-{time.time_ns()}", description="strict signature compat"
        )
    ).data
    try:
        key = new_private_key()
        public_pem = key.public_key().public_bytes(
            serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
        ).decode()
        api_key = identity.upload_api_key(user.id, oci.identity.models.CreateApiKeyDetails(key=public_pem)).data
        try:
            yield {"user_id": user.id, "fingerprint": api_key.fingerprint, "key_file": write_private_key(key)}
        finally:
            identity.delete_api_key(user.id, api_key.fingerprint)
    finally:
        identity.delete_user(user.id)


def signed_with(uploaded_key, key_file):
    """A config signing as the uploaded key's user and fingerprint, with the private key in key_file."""
    return {
        "user": uploaded_key["user_id"],
        "fingerprint": uploaded_key["fingerprint"],
        "tenancy": TENANCY,
        "region": "us-ashburn-1",
        "key_file": key_file,
    }


def test_an_uploaded_api_key_signs_identity_requests(uploaded_key):
    client = oci.identity.IdentityClient(signed_with(uploaded_key, uploaded_key["key_file"]), service_endpoint=ENDPOINT)
    assert client.get_user(uploaded_key["user_id"]).data.id == uploaded_key["user_id"]


def test_an_uploaded_api_key_signs_object_storage_including_an_unsigned_body_put(uploaded_key):
    client = oci.object_storage.ObjectStorageClient(
        signed_with(uploaded_key, uploaded_key["key_file"]), service_endpoint=ENDPOINT
    )
    namespace = client.get_namespace().data
    bucket = f"py-strict-{time.time_ns()}"
    client.create_bucket(namespace, oci.object_storage.models.CreateBucketDetails(name=bucket, compartment_id=TENANCY))
    try:
        body = b"signed without its body"
        client.put_object(namespace, bucket, "strict.txt", body)

        assert client.get_object(namespace, bucket, "strict.txt").data.content == body
    finally:
        for listed in client.list_objects(namespace, bucket).data.objects:
            client.delete_object(namespace, bucket, listed.name)
        client.delete_bucket(namespace, bucket)


def test_the_uploaded_key_id_signed_with_another_key_is_not_authenticated(uploaded_key):
    client = oci.identity.IdentityClient(
        signed_with(uploaded_key, write_private_key(new_private_key())),
        service_endpoint=ENDPOINT,
        retry_strategy=oci.retry.NoneRetryStrategy(),
    )
    with pytest.raises(oci.exceptions.ServiceError) as error:
        client.get_user(uploaded_key["user_id"])
    assert error.value.status == 401
    assert error.value.code == "NotAuthenticated"
