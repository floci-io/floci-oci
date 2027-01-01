"""Connector Hub: a stream archived to a bucket and filtered log entries sent to a stream via the OCI Python SDK."""

import base64
import datetime
import gzip
import json
import time

import oci
import pytest

from conftest import ENDPOINT, NAMESPACE, TENANCY


@pytest.fixture(scope="module")
def connectors(sdk_config):
    return oci.sch.ServiceConnectorClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="module")
def streams(sdk_config):
    return oci.streaming.StreamClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture
def new_stream(sdk_config):
    admin = oci.streaming.StreamAdminClient(sdk_config, service_endpoint=ENDPOINT)
    created = []

    def create():
        stream_id = admin.create_stream(oci.streaming.models.CreateStreamDetails(
            name=f"py-sch-{time.time_ns()}", partitions=1, compartment_id=TENANCY)).data.id
        created.append(stream_id)
        oci.wait_until(admin, admin.get_stream(stream_id), "lifecycle_state", "ACTIVE", max_wait_seconds=120)
        return stream_id

    yield create
    for stream_id in created:
        admin.delete_stream(stream_id)


def finished(client, response):
    work_request = client.get_work_request(response.headers["opc-work-request-id"]).data
    assert work_request.status == "SUCCEEDED"
    return work_request.resources[0].identifier


def eventually(read, seconds=30):
    deadline = time.time() + seconds
    while time.time() < deadline:
        value = read()
        if value:
            return value
        time.sleep(0.5)
    raise AssertionError(f"nothing arrived in {seconds} seconds")


def messages(streams, stream_id):
    cursor = streams.create_cursor(stream_id, oci.streaming.models.CreateCursorDetails(
        partition="0", type="TRIM_HORIZON")).data.value
    return streams.get_messages(stream_id, cursor).data


def test_stream_is_archived_to_a_bucket(connectors, streams, new_stream, sdk_config):
    object_storage = oci.object_storage.ObjectStorageClient(sdk_config, service_endpoint=ENDPOINT)
    bucket = f"py-sch-{time.time_ns()}"
    object_storage.create_bucket(NAMESPACE, oci.object_storage.models.CreateBucketDetails(
        name=bucket, compartment_id=TENANCY))
    stream_id = new_stream()
    connector_id = finished(connectors, connectors.create_service_connector(
        oci.sch.models.CreateServiceConnectorDetails(
            compartment_id=TENANCY, display_name="py-archive",
            source=oci.sch.models.StreamingSourceDetails(
                stream_id=stream_id, cursor=oci.sch.models.TrimHorizonStreamingCursor()),
            target=oci.sch.models.ObjectStorageTargetDetails(
                bucket_name=bucket, object_name_prefix="orders", batch_rollover_time_in_ms=1000))))
    try:
        connector = connectors.get_service_connector(connector_id).data
        assert connector.lifecycle_state == "ACTIVE"
        assert isinstance(connector.source.cursor, oci.sch.models.TrimHorizonStreamingCursor)
        assert connector.target.namespace == NAMESPACE
        assert connector_id in [c.id for c in connectors.list_service_connectors(TENANCY).data.items]

        streams.put_messages(stream_id, oci.streaming.models.PutMessagesDetails(messages=[
            oci.streaming.models.PutMessagesDetailsEntry(value=base64.b64encode(b"hello").decode())]))

        written = eventually(lambda: object_storage.list_objects(NAMESPACE, bucket).data.objects)
        assert written[0].name.startswith(f"orders/{connector_id}/")
        body = object_storage.get_object(NAMESPACE, bucket, written[0].name).data.content
        assert [base64.b64decode(json.loads(line)["value"]) for line in gzip.decompress(body).splitlines()] == [b"hello"]
    finally:
        finished(connectors, connectors.delete_service_connector(connector_id))
        for item in object_storage.list_objects(NAMESPACE, bucket).data.objects:
            object_storage.delete_object(NAMESPACE, bucket, item.name)
        object_storage.delete_bucket(NAMESPACE, bucket)
    assert connectors.get_service_connector(connector_id).data.lifecycle_state == "DELETED"


def test_filtered_log_entries_reach_a_stream(connectors, streams, new_stream, sdk_config):
    management = oci.logging.LoggingManagementClient(sdk_config, service_endpoint=ENDPOINT)
    ingestion = oci.loggingingestion.LoggingClient(sdk_config, service_endpoint=ENDPOINT)
    group_id = finished(management, management.create_log_group(oci.logging.models.CreateLogGroupDetails(
        compartment_id=TENANCY, display_name=f"py-sch-{time.time_ns()}")))
    log_id = finished(management, management.create_log(group_id, oci.logging.models.CreateLogDetails(
        display_name="app", log_type="CUSTOM")))
    stream_id = new_stream()
    connector_id = finished(connectors, connectors.create_service_connector(
        oci.sch.models.CreateServiceConnectorDetails(
            compartment_id=TENANCY, display_name="py-errors",
            source=oci.sch.models.LoggingSourceDetails(log_sources=[oci.sch.models.LogSource(
                compartment_id=TENANCY, log_group_id=group_id, log_id=log_id)]),
            tasks=[oci.sch.models.LogRuleTaskDetails(condition="data.level = 'ERROR'")],
            target=oci.sch.models.StreamingTargetDetails(stream_id=stream_id))))
    try:
        ingestion.put_logs(log_id, oci.loggingingestion.models.PutLogsDetails(
            specversion="1.0", log_entry_batches=[oci.loggingingestion.models.LogEntryBatch(
                source="web-1", type="app", defaultlogentrytime=datetime.datetime.now(datetime.timezone.utc),
                entries=[oci.loggingingestion.models.LogEntry(id=level, data=json.dumps({"level": level}))
                         for level in ("INFO", "ERROR")])]))

        delivered = eventually(lambda: messages(streams, stream_id))
        assert [json.loads(base64.b64decode(m.value))["id"] for m in delivered] == ["ERROR"]

        finished(connectors, connectors.deactivate_service_connector(connector_id))
        assert connectors.get_service_connector(connector_id).data.lifecycle_state == "INACTIVE"
    finally:
        finished(connectors, connectors.delete_service_connector(connector_id))
        management.delete_log(group_id, log_id)
        management.delete_log_group(group_id)
