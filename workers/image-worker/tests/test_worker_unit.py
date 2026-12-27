import io
import json
import unittest
import uuid

from PIL import Image

from main import ProcessingFailure, _process_grayscale, invalid_message_identity, validate_message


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


if __name__ == "__main__":
    unittest.main()
