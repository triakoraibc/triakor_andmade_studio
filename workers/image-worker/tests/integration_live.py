import base64
import argparse
import hashlib
import hmac
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import unittest

import cv2
import numpy as np


API_URL = os.environ.get("PLATFORM_API_URL", "http://127.0.0.1:8080").rstrip("/")
JWT_ISSUER = os.environ["JWT_ISSUER"]
JWT_HMAC_SECRET = os.environ["JWT_HMAC_SECRET"].encode("utf-8")
TENANT_ID = os.environ["HUMANCRAFT_TEST_TENANT_ID"]


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _token(tenant_id: str) -> str:
    now = int(time.time())
    header = _b64url(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
    claims = _b64url(
        json.dumps(
            {
                "iss": JWT_ISSUER,
                "aud": os.environ.get("JWT_AUDIENCE", "humancraft-platform-api"),
                "sub": "p0-live-integration",
                "iat": now,
                "exp": now + 600,
                "tenant_ids": [tenant_id],
                "roles": ["ASSET_WRITE", "ASSET_READ", "JOB_WRITE", "JOB_READ"],
            },
            separators=(",", ":"),
        ).encode()
    )
    signing_input = f"{header}.{claims}".encode("ascii")
    signature = hmac.new(JWT_HMAC_SECRET, signing_input, hashlib.sha256).digest()
    return f"{signing_input.decode('ascii')}.{_b64url(signature)}"


def _request(method: str, path: str, token: str, body: bytes | None = None,
             content_type: str | None = None, extra_headers: dict[str, str] | None = None):
    headers = {
        "Authorization": f"Bearer {token}",
        "X-Tenant-ID": TENANT_ID,
        "Accept": "application/json",
    }
    if content_type:
        headers["Content-Type"] = content_type
    if extra_headers:
        headers.update(extra_headers)
    request = urllib.request.Request(
        API_URL + path,
        data=body,
        headers=headers,
        method=method,
    )
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.read()


def _submit_existing_asset(asset_id: str) -> dict:
    token = _token(TENANT_ID)
    job_payload = json.dumps(
        {"assetId": asset_id, "operation": "test.grayscale"}
    ).encode()
    idempotency_key = "p0-live-retry-" + str(uuid.uuid4())
    correlation_id = str(uuid.uuid4())
    status, body = _request(
        "POST",
        "/api/v1/jobs",
        token,
        job_payload,
        "application/json",
        {
            "Idempotency-Key": idempotency_key,
            "X-Correlation-ID": correlation_id,
        },
    )
    if status != 202:
        raise RuntimeError(f"Job submission returned HTTP {status}: {body[:1000]!r}")
    return json.loads(body)


def _wait_for_job(job_id: str, expected_status: str, attempts: int | None) -> dict:
    token = _token(TENANT_ID)
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        status, body = _request("GET", f"/api/v1/jobs/{job_id}", token)
        if status != 200:
            raise RuntimeError(f"Job status request returned HTTP {status}: {body[:1000]!r}")
        state = json.loads(body)
        if state["status"] in ("COMPLETED", "FAILED", "DEAD_LETTER"):
            break
        time.sleep(0.5)
    if state["status"] != expected_status:
        raise AssertionError(f"Expected {expected_status}, got {state['status']}: {state}")
    if attempts is not None and int(state["attempts"]) != attempts:
        raise AssertionError(f"Expected {attempts} attempts, got {state['attempts']}: {state}")
    print(json.dumps(state, sort_keys=True))
    return state


class LiveProcessingIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.token = _token(TENANT_ID)

    def test_api_to_rabbitmq_worker_and_persisted_result(self):
        pixels = np.zeros((8, 8, 3), dtype=np.uint8)
        pixels[:] = (10, 30, 200)
        encoded_ok, encoded_source = cv2.imencode(
            ".png", pixels)
        self.assertTrue(encoded_ok)
        source = encoded_source.tobytes()
        boundary = "----p0-" + uuid.uuid4().hex
        multipart = (
            f"--{boundary}\r\n"
            'Content-Disposition: form-data; name="file"; filename="p0-source.png"\r\n'
            "Content-Type: image/png\r\n\r\n"
        ).encode() + source + f"\r\n--{boundary}--\r\n".encode()

        status, response_body = _request(
            "POST",
            "/api/v1/assets",
            self.token,
            multipart,
            f"multipart/form-data; boundary={boundary}",
        )
        self.assertEqual(201, status, response_body.decode("utf-8", errors="replace"))
        asset = json.loads(response_body)
        source_sha256 = hashlib.sha256(source).hexdigest()
        self.assertEqual(source_sha256, asset["sha256"])
        self.assertNotIn("storageKey", asset)
        self.assertNotIn("persistedKey", asset)
        grant_status, grant_body = _request(
            "GET", f"/api/v1/assets/{asset['id']}/download-grant", self.token
        )
        self.assertEqual(200, grant_status, grant_body.decode("utf-8", errors="replace"))
        asset_grant = json.loads(grant_body)["grant"]
        source_status, persisted_source = _request(
            "GET", f"/api/v1/assets/download?assetId={asset['id']}",
            self.token, extra_headers={"X-Download-Grant": asset_grant},
        )
        self.assertEqual(200, source_status)
        self.assertEqual(source, persisted_source)

        idempotency_key = "p0-live-" + str(uuid.uuid4())
        correlation_id = str(uuid.uuid4())
        submit_body = json.dumps(
            {"assetId": asset["id"], "operation": "test.grayscale"}
        ).encode()
        submit_headers = {
            "Idempotency-Key": idempotency_key,
            "X-Correlation-ID": correlation_id,
        }
        status, response_body = _request(
            "POST", "/api/v1/jobs", self.token, submit_body,
            "application/json", submit_headers,
        )
        self.assertEqual(202, status, response_body.decode("utf-8", errors="replace"))
        job = json.loads(response_body)

        duplicate_status, duplicate_body = _request(
            "POST", "/api/v1/jobs", self.token, submit_body,
            "application/json", submit_headers,
        )
        self.assertEqual(202, duplicate_status)
        self.assertEqual(job["id"], json.loads(duplicate_body)["id"])

        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            status, state_body = _request(
                "GET", f"/api/v1/jobs/{job['id']}", self.token
            )
            self.assertEqual(200, status, state_body.decode("utf-8", errors="replace"))
            state = json.loads(state_body)
            if state["status"] in ("COMPLETED", "FAILED", "DEAD_LETTER"):
                break
            time.sleep(0.5)
        self.assertEqual("COMPLETED", state["status"], state_body.decode("utf-8"))

        result_status, result_body = _request(
            "GET", f"/api/v1/jobs/{job['id']}/result", self.token
        )
        self.assertEqual(200, result_status, result_body.decode("utf-8", errors="replace"))
        result = json.loads(result_body)
        self.assertEqual(job["id"], result["jobId"])
        self.assertNotIn("storageKey", result)
        result_grant_status, result_grant_body = _request(
            "GET", f"/api/v1/jobs/{job['id']}/result/download-grant", self.token
        )
        self.assertEqual(200, result_grant_status,
            result_grant_body.decode("utf-8", errors="replace"))
        result_grant = json.loads(result_grant_body)["grant"]
        download_status, derivative = _request(
            "GET", f"/api/v1/jobs/{job['id']}/result/download", self.token,
            extra_headers={"X-Download-Grant": result_grant},
        )
        self.assertEqual(200, download_status)
        derivative_sha256 = hashlib.sha256(derivative).hexdigest()
        self.assertEqual(result["sha256"], derivative_sha256)
        self.assertNotEqual(source_sha256, derivative_sha256)
        processed = cv2.imdecode(
            np.frombuffer(derivative, dtype=np.uint8), cv2.IMREAD_UNCHANGED)
        self.assertEqual(2, processed.ndim)
        self.assertEqual((8, 8), processed.shape)

        other_tenant_token = _token(str(uuid.uuid4()))
        denied_status, _ = _request(
            "GET", f"/api/v1/jobs/{job['id']}", other_tenant_token
        )
        self.assertEqual(403, denied_status)

        bad_boundary = "----p0-invalid-" + uuid.uuid4().hex
        invalid_multipart = (
            f"--{bad_boundary}\r\n"
            'Content-Disposition: form-data; name="file"; filename="fake.png"\r\n'
            "Content-Type: image/png\r\n\r\nnot a png"
            f"\r\n--{bad_boundary}--\r\n"
        ).encode()
        invalid_status, _ = _request(
            "POST",
            "/api/v1/assets",
            self.token,
            invalid_multipart,
            f"multipart/form-data; boundary={bad_boundary}",
        )
        self.assertEqual(400, invalid_status)

        print(
            json.dumps(
                {
                    "assetId": asset["id"],
                    "sourceSha256": source_sha256,
                    "jobId": job["id"],
                    "correlationId": correlation_id,
                    "status": state["status"],
                    "resultId": result["id"],
                    "derivativeSha256": derivative_sha256,
                    "duplicateSubmissionId": json.loads(duplicate_body)["id"],
                    "crossTenantStatus": denied_status,
                    "invalidUploadStatus": invalid_status,
                },
                sort_keys=True,
            )
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--submit-existing-asset")
    parser.add_argument("--wait-job")
    parser.add_argument("--expect-status")
    parser.add_argument("--expect-attempts", type=int)
    args = parser.parse_args()
    if args.submit_existing_asset:
        print(json.dumps(_submit_existing_asset(args.submit_existing_asset), sort_keys=True))
    elif args.wait_job:
        if not args.expect_status:
            parser.error("--expect-status is required with --wait-job")
        _wait_for_job(args.wait_job, args.expect_status, args.expect_attempts)
    elif args.expect_status or args.expect_attempts is not None:
        parser.error("--expect-status and --expect-attempts require --wait-job")
    else:
        unittest.main(verbosity=2)
