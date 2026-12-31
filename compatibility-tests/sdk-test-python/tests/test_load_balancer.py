"""Load Balancer management plane validated through the real oci Python SDK."""

import datetime

import oci
import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

from conftest import ENDPOINT, TENANCY


@pytest.fixture(scope="module")
def load_balancer(sdk_config):
    return oci.load_balancer.LoadBalancerClient(sdk_config, service_endpoint=ENDPOINT)


def self_signed_certificate(key_format, passphrase):
    """A certificate and its private key encrypted with the passphrase, both in PEM."""
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "py-compat-lb")])
    now = datetime.datetime.now(datetime.timezone.utc)
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now)
        .not_valid_after(now + datetime.timedelta(days=1))
        .sign(key, hashes.SHA256())
    )
    return (
        certificate.public_bytes(serialization.Encoding.PEM).decode(),
        key.private_bytes(
            serialization.Encoding.PEM,
            key_format,
            serialization.BestAvailableEncryption(passphrase.encode()),
        ).decode(),
    )


def test_catalogs_are_listed(load_balancer):
    assert "flexible" in [shape.name for shape in load_balancer.list_shapes(compartment_id=TENANCY).data]
    assert "ROUND_ROBIN" in [policy.name for policy in load_balancer.list_policies(compartment_id=TENANCY).data]
    assert "HTTP" in [protocol.name for protocol in load_balancer.list_protocols(compartment_id=TENANCY).data]


def test_load_balancer_lifecycle(load_balancer, network):
    created = load_balancer.create_load_balancer(
        oci.load_balancer.models.CreateLoadBalancerDetails(
            compartment_id=TENANCY,
            display_name="py-compat-lb",
            shape_name="flexible",
            shape_details=oci.load_balancer.models.ShapeDetails(
                minimum_bandwidth_in_mbps=10, maximum_bandwidth_in_mbps=100
            ),
            subnet_ids=[network["subnet_id"]],
        )
    )
    work_request = load_balancer.get_work_request(created.headers["opc-work-request-id"]).data
    assert work_request.lifecycle_state == "SUCCEEDED"
    load_balancer_id = work_request.load_balancer_id

    # Every check sits inside the try, so a failure still deletes the load balancer it created.
    try:
        load_balancer.create_backend_set(
            oci.load_balancer.models.CreateBackendSetDetails(
                name="web",
                policy="ROUND_ROBIN",
                health_checker=oci.load_balancer.models.HealthCheckerDetails(protocol="TCP", port=8080),
            ),
            load_balancer_id,
        )
        load_balancer.create_backend(
            oci.load_balancer.models.CreateBackendDetails(ip_address="10.0.0.3", port=8080),
            load_balancer_id,
            "web",
        )
        load_balancer.create_listener(
            oci.load_balancer.models.CreateListenerDetails(
                name="tcp", default_backend_set_name="web", port=443, protocol="TCP"
            ),
            load_balancer_id,
        )
        public_certificates = {}
        for name, key_format in (
            ("cert", serialization.PrivateFormat.PKCS8),
            ("openssl", serialization.PrivateFormat.TraditionalOpenSSL),
        ):
            public_certificates[name], private_key = self_signed_certificate(key_format, "changeit")
            load_balancer.create_certificate(
                oci.load_balancer.models.CreateCertificateDetails(
                    certificate_name=name,
                    public_certificate=public_certificates[name],
                    private_key=private_key,
                    passphrase="changeit",
                ),
                load_balancer_id,
            )
        load_balancer.create_listener(
            oci.load_balancer.models.CreateListenerDetails(
                name="https",
                default_backend_set_name="web",
                port=8443,
                protocol="HTTP",
                ssl_configuration=oci.load_balancer.models.SSLConfigurationDetails(certificate_name="cert"),
            ),
            load_balancer_id,
        )

        models = oci.load_balancer.models
        load_balancer.create_rule_set(
            load_balancer_id,
            models.CreateRuleSetDetails(
                name="to_https",
                items=[
                    models.RedirectRule(
                        conditions=[models.PathMatchCondition(attribute_value="/", operator="PREFIX_MATCH")],
                        redirect_uri=models.RedirectUri(protocol="HTTPS", port=8443),
                        response_code=301,
                    ),
                    models.RemoveHttpResponseHeaderRule(header="Server"),
                ],
            ),
        )
        load_balancer.create_listener(
            models.CreateListenerDetails(
                name="http", default_backend_set_name="web", port=80, protocol="HTTP", rule_set_names=["to_https"]
            ),
            load_balancer_id,
        )
        rules = load_balancer.list_listener_rules(load_balancer_id, "http").data
        assert [(rule.rule_set_name, rule.rule.action) for rule in rules] == [
            ("to_https", "REDIRECT"), ("to_https", "REMOVE_HTTP_RESPONSE_HEADER")]
        redirect = load_balancer.get_rule_set(load_balancer_id, "to_https").data.items[0]
        assert (redirect.response_code, redirect.redirect_uri.port) == (301, 8443)
        with pytest.raises(oci.exceptions.ServiceError) as in_use:
            load_balancer.delete_rule_set(load_balancer_id, "to_https")
        assert in_use.value.status == 409

        lb = load_balancer.get_load_balancer(load_balancer_id).data
        assert lb.lifecycle_state == "ACTIVE"
        assert lb.listeners["tcp"].port == 443
        assert lb.listeners["https"].ssl_configuration.certificate_name == "cert"
        assert lb.listeners["https"].ssl_configuration.protocols == ["TLSv1.2"]
        certificates = load_balancer.list_certificates(load_balancer_id).data
        assert {
            certificate.certificate_name: certificate.public_certificate for certificate in certificates
        } == public_certificates
        with pytest.raises(oci.exceptions.ServiceError) as in_use:
            load_balancer.delete_certificate(load_balancer_id, "cert")
        assert in_use.value.status == 409
        assert [backend.name for backend in lb.backend_sets["web"].backends] == ["10.0.0.3:8080"]
        assert load_balancer.get_backend(load_balancer_id, "web", "10.0.0.3:8080").data.weight == 1
        # 10.0.0.3 answers nothing: UNKNOWN until its first health check, CRITICAL after.
        assert load_balancer.get_backend_set_health(load_balancer_id, "web").data.status in ("UNKNOWN", "CRITICAL")
        assert load_balancer_id in [
            summary.id for summary in load_balancer.list_load_balancers(compartment_id=TENANCY).data
        ]
    finally:
        deleted = load_balancer.delete_load_balancer(load_balancer_id)
        assert load_balancer.get_work_request(deleted.headers["opc-work-request-id"]).data.lifecycle_state == "SUCCEEDED"
    assert load_balancer.get_load_balancer(load_balancer_id).data.lifecycle_state == "DELETED"
