import io
import json
import unittest
import uuid
from types import SimpleNamespace
from unittest.mock import patch

import pika
from PIL import Image

from main import (
    ProcessingFailure,
    WorkerApiUnavailable,
    _consume_message,
    _process_grayscale,
    _publish_retry,
    invalid_message_identity,
    validate_message,
)


class PublishChannel:
    def __init__(self):
        self.published = []
        self.events = []

    def basic_publish(self, **message):
        self.published.append(message)
        self.events.append("publish")

    def basic_ack(self, **ack):
        self.events.append("ack")

    def basic_nack(self, **nack):
        self.events.append("nack")


class WorkerContractTests(unittest.TestCase):
    def message(self):
        return {
            "schemaVersion": 1,
            "jobId": str(uuid.uuid4()),
            "tenantId": str(uuid.uuid4()),
            "assetId": str(uuid.uuid4()),
            "correlationId": "unit-test-correlation",
            "operation": "test.grayscale",
        }

    def test_valid_message_matches_contract(self):
        message = self.message()
        decoded = validate_message(
            json.dumps(message).encode("utf-8"),
            message["jobId"],
        )
        self.assertEqual(message, decoded)

    def test_rejects_unknown_fields_and_wrong_schema_version(self):
        message = self.message()
        message["unexpected"] = True
        with self.assertRaises(ValueError):
            validate_message(json.dumps(message).encode("utf-8"), None)

        message = self.message()
        message["schemaVersion"] = 2
        with self.assertRaises(ValueError):
            validate_message(json.dumps(message).encode("utf-8"), None)

    def test_rejects_message_id_mismatch(self):
        with self.assertRaises(ValueError):
            validate_message(
                json.dumps(self.message()).encode("utf-8"),
                str(uuid.uuid4()),
            )

    def test_extracts_only_valid_job_and_tenant_ids_from_invalid_message(self):
        message = self.message()
        message.pop("schemaVersion")
        self.assertEqual(
            (message["jobId"], message["tenantId"]),
            invalid_message_identity(json.dumps(message).encode("utf-8")),
        )
        self.assertIsNone(invalid_message_identity(b"not-json"))

    def test_grayscale_transform_is_deterministic_png(self):
        source = io.BytesIO()
        Image.new("RGB", (2, 1), color=(200, 30, 10)).save(source, format="PNG")

        first = _process_grayscale(source.getvalue())
        second = _process_grayscale(source.getvalue())
        self.assertEqual(first, second)
        with Image.open(io.BytesIO(first)) as output:
            self.assertEqual("PNG", output.format)
            self.assertEqual("L", output.mode)
            self.assertEqual((2, 1), output.size)

    def test_rejects_empty_source(self):
        with self.assertRaises(ProcessingFailure):
            _process_grayscale(b"")

    def test_transport_retry_increments_header_and_uses_retry_queue(self):
        channel = PublishChannel()
        properties = pika.BasicProperties(message_id="job-1", headers={})
        config = {
            "retry_queue": "processing.retry",
            "dead_letter_queue": "processing.dead",
            "transport_max_retries": 2,
        }

        _publish_retry(channel, config, b"{}", properties, "API_UNAVAILABLE")

        published = channel.published[0]
        self.assertEqual("processing.retry", published["routing_key"])
        self.assertEqual(1, published["properties"].headers["x-worker-retry-count"])
        self.assertTrue(published["mandatory"])

    def test_exhausted_transport_retries_are_sent_to_dead_letter_queue(self):
        channel = PublishChannel()
        properties = pika.BasicProperties(
            message_id="job-1",
            headers={"x-worker-retry-count": 2},
        )
        config = {
            "retry_queue": "processing.retry",
            "dead_letter_queue": "processing.dead",
            "transport_max_retries": 2,
        }

        _publish_retry(channel, config, b"{}", properties, "API_UNAVAILABLE")

        published = channel.published[0]
        self.assertEqual("processing.dead", published["routing_key"])
        self.assertEqual(
            "API_UNAVAILABLE",
            published["properties"].headers["x-worker-dead-letter-reason"],
        )
        self.assertTrue(published["mandatory"])

    def test_invalid_transport_retry_count_is_dead_lettered(self):
        channel = PublishChannel()
        properties = pika.BasicProperties(
            message_id="job-1",
            headers={"x-worker-retry-count": -1},
        )
        config = {
            "retry_queue": "processing.retry",
            "dead_letter_queue": "processing.dead",
            "transport_max_retries": 2,
        }

        _publish_retry(channel, config, b"{}", properties, "API_UNAVAILABLE")

        published = channel.published[0]
        self.assertEqual("processing.dead", published["routing_key"])
        self.assertEqual(
            "INVALID_TRANSPORT_RETRY_COUNT",
            published["properties"].headers["x-worker-dead-letter-reason"],
        )

    @patch("main._json_call", side_effect=WorkerApiUnavailable("API unavailable"))
    def test_api_outage_publishes_retry_before_acknowledging_delivery(self, _json_call):
        message = self.message()
        channel = PublishChannel()
        config = {
            "retry_queue": "processing.retry",
            "dead_letter_queue": "processing.dead",
            "transport_max_retries": 2,
        }

        _consume_message(
            channel,
            SimpleNamespace(delivery_tag=1),
            pika.BasicProperties(message_id=message["jobId"], headers={}),
            json.dumps(message).encode("utf-8"),
            config,
        )

        self.assertEqual(["publish", "ack"], channel.events)
        self.assertEqual("processing.retry", channel.published[0]["routing_key"])


if __name__ == "__main__":
    unittest.main()
