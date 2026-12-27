import hashlib
import json
import logging
import os
import threading
import time
import uuid
from contextlib import asynccontextmanager
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import cv2
import numpy as np
import pika
from fastapi import FastAPI

logging.basicConfig(level=os.environ.get("LOG_LEVEL", "INFO"))
logger = logging.getLogger("humancraft.image_worker")
MAX_SOURCE_BYTES = 20 * 1024 * 1024
MAX_IMAGE_PIXELS = 80_000_000
JPEG_START_OF_FRAME_MARKERS = {
    0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
}
MAX_TRANSPORT_RETRIES = 10
stop_event = threading.Event()
consumer_ready = threading.Event()


class WorkerApiUnavailable(Exception):
    pass


class ProcessingFailure(Exception):
    def __init__(self, code: str, message: str, retryable: bool) -> None:
        super().__init__(message)
        self.code = code
        self.retryable = retryable


class WorkerApiError(Exception):
    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status


def _json_log(event: str, **fields: Any) -> None:
    logger.info(json.dumps({"event": event, **fields}, sort_keys=True))


def _config() -> dict[str, Any]:
    token = os.environ.get("WORKER_SHARED_TOKEN", "")
    if len(token.encode("utf-8")) < 32:
        raise RuntimeError("WORKER_SHARED_TOKEN must contain at least 32 UTF-8 bytes")
    config = {
        "api_url": os.environ.get("PLATFORM_API_URL", "http://127.0.0.1:8080").rstrip("/"),
        "worker_token": token,
        "rabbit_host": os.environ.get("RABBITMQ_HOST", "127.0.0.1"),
        "rabbit_port": int(os.environ.get("RABBITMQ_PORT", "5672")),
        "rabbit_user": os.environ.get("RABBITMQ_USERNAME", "guest"),
        "rabbit_password": os.environ.get("RABBITMQ_PASSWORD", "guest"),
        "rabbit_vhost": os.environ.get("RABBITMQ_VHOST", "/"),
        "queue": os.environ.get("RABBITMQ_QUEUE", "humancraft.processing"),
        "retry_queue": os.environ.get("RABBITMQ_RETRY_QUEUE", "humancraft.processing.retry"),
        "dead_letter_queue": os.environ.get("RABBITMQ_DEAD_LETTER_QUEUE", "humancraft.processing.dead"),
        "retry_delay_ms": int(os.environ.get("RABBITMQ_RETRY_DELAY_MS", "2000")),
        "transport_max_retries": int(
            os.environ.get("WORKER_TRANSPORT_MAX_RETRIES", str(MAX_TRANSPORT_RETRIES))
        ),
        "api_timeout_seconds": float(os.environ.get("PLATFORM_API_TIMEOUT_SECONDS", "10")),
        "test_fail_job_id": os.environ.get("WORKER_TEST_FAIL_JOB_ID", ""),
        "test_fail_first_attempts": int(os.environ.get("WORKER_TEST_FAIL_FIRST_ATTEMPTS", "0")),
        "test_processing_delay_seconds": float(
            os.environ.get("WORKER_TEST_PROCESSING_DELAY_SECONDS", "0")
        ),
    }
    if config["transport_max_retries"] < 1:
        raise RuntimeError("WORKER_TRANSPORT_MAX_RETRIES must be at least 1")
    return config


def validate_message(body: bytes, message_id: str | None) -> dict[str, Any]:
    try:
        message = json.loads(body)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError("Message body is not valid JSON") from exc
    required = {
        "schemaVersion",
        "jobId",
        "tenantId",
        "assetId",
        "correlationId",
        "operation",
    }
    if not isinstance(message, dict) or set(message) != required:
        raise ValueError("Message fields do not match processing-job schema v1")
    if type(message["schemaVersion"]) is not int or message["schemaVersion"] != 1:
        raise ValueError("Unsupported processing-job schema version")
    for field in ("jobId", "tenantId", "assetId"):
        if not isinstance(message[field], str):
            raise ValueError(f"{field} must be a UUID string")
        uuid.UUID(message[field])
    for field in ("correlationId", "operation"):
        if not isinstance(message[field], str) or not message[field].strip():
            raise ValueError(f"{field} must be a non-empty string")
    if message_id and message_id != message["jobId"]:
        raise ValueError("AMQP message ID does not match jobId")
    return message


def invalid_message_identity(body: bytes) -> tuple[str, str] | None:
    try:
        message = json.loads(body)
        if not isinstance(message, dict):
            return None
        job_id = message.get("jobId")
        tenant_id = message.get("tenantId")
        if not isinstance(job_id, str) or not isinstance(tenant_id, str):
            return None
        return str(uuid.UUID(job_id)), str(uuid.UUID(tenant_id))
    except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
        return None


def _api_request(
    config: dict[str, Any],
    path: str,
    method: str = "GET",
    body: bytes | None = None,
    content_type: str | None = None,
    tenant_id: str | None = None,
    headers: dict[str, str] | None = None,
) -> tuple[bytes, Any]:
    request_headers = {
        "X-Worker-Token": config["worker_token"],
        "Accept": "application/json",
    }
    if tenant_id:
        request_headers["X-Tenant-ID"] = tenant_id
    if content_type:
        request_headers["Content-Type"] = content_type
    if headers:
        request_headers.update(headers)
    request = Request(
        config["api_url"] + path,
        data=body,
        headers=request_headers,
        method=method,
    )
    try:
        with urlopen(request, timeout=config["api_timeout_seconds"]) as response:
            return response.read(), response.headers
    except HTTPError as exc:
        error_body = exc.read(1024).decode("utf-8", errors="replace")
        if exc.code >= 500 or exc.code in (408, 429):
            raise WorkerApiUnavailable(f"Platform API returned HTTP {exc.code}") from exc
        raise WorkerApiError(exc.code, error_body) from exc
    except (URLError, TimeoutError, OSError) as exc:
        raise WorkerApiUnavailable("Platform API is unavailable") from exc


def _json_call(
    config: dict[str, Any],
    path: str,
    method: str,
    payload: dict[str, Any],
    tenant_id: str,
) -> dict[str, Any]:
    body, _ = _api_request(
        config,
        path,
        method,
        json.dumps(payload, separators=(",", ":")).encode("utf-8"),
        "application/json",
        tenant_id,
    )
    try:
        decoded = json.loads(body)
    except json.JSONDecodeError as exc:
        raise WorkerApiUnavailable("Platform API returned invalid JSON") from exc
    if not isinstance(decoded, dict):
        raise WorkerApiUnavailable("Platform API returned an invalid response")
    return decoded


def _image_dimensions(source: bytes) -> tuple[int, int] | None:
    if source.startswith(b"\x89PNG\r\n\x1a\n"):
        if len(source) < 24 or source[12:16] != b"IHDR":
            return None
        return int.from_bytes(source[16:20], "big"), int.from_bytes(source[20:24], "big")

    if not source.startswith(b"\xff\xd8"):
        return None
    offset = 2
    while offset < len(source):
        if source[offset] != 0xFF:
            return None
        while offset < len(source) and source[offset] == 0xFF:
            offset += 1
        if offset >= len(source):
            return None
        marker = source[offset]
        offset += 1
        if marker in (0xD8, 0xD9, 0x01) or 0xD0 <= marker <= 0xD7:
            continue
        if offset + 2 > len(source):
            return None
        segment_length = int.from_bytes(source[offset:offset + 2], "big")
        if segment_length < 2 or offset + segment_length > len(source):
            return None
        if marker in JPEG_START_OF_FRAME_MARKERS:
            if segment_length < 7:
                return None
            height = int.from_bytes(source[offset + 3:offset + 5], "big")
            width = int.from_bytes(source[offset + 5:offset + 7], "big")
            return width, height
        if marker == 0xDA:
            return None
        offset += segment_length
    return None


def _process_grayscale(source: bytes) -> bytes:
    if not source or len(source) > MAX_SOURCE_BYTES:
        raise ProcessingFailure("SOURCE_SIZE_INVALID", "Source is empty or exceeds 20 MiB", False)
    if not (source.startswith(b"\x89PNG\r\n\x1a\n") or source.startswith(b"\xff\xd8\xff")):
        raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Source must be a PNG or JPEG image", False)
    dimensions = _image_dimensions(source)
    if dimensions is None:
        raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Source image dimensions could not be read", False)
    width, height = dimensions
    if width <= 0 or height <= 0 or width * height > MAX_IMAGE_PIXELS:
        raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Source image dimensions exceed the pixel limit", False)
    try:
        image = cv2.imdecode(np.frombuffer(source, dtype=np.uint8), cv2.IMREAD_UNCHANGED)
        if image is None or image.ndim not in (2, 3):
            raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Source image could not be decoded", False)
        decoded_height, decoded_width = image.shape[:2]
        if decoded_width != width or decoded_height != height:
            raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Decoded image dimensions do not match its header", False)
        if image.ndim == 2:
            grayscale = image
        elif image.shape[2] == 3:
            grayscale = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
        elif image.shape[2] == 4:
            grayscale = cv2.cvtColor(image, cv2.COLOR_BGRA2GRAY)
        else:
            raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Source image has an unsupported channel layout", False)
    except cv2.error as exc:
        raise ProcessingFailure("SOURCE_IMAGE_INVALID", "Source image could not be decoded", False) from exc

    try:
        success, result = cv2.imencode(
            ".png", grayscale, [cv2.IMWRITE_PNG_COMPRESSION, 9])
    except cv2.error as exc:
        raise ProcessingFailure("RESULT_ENCODING_FAILED", "Could not encode grayscale result", True) from exc
    if not success:
        raise ProcessingFailure("RESULT_ENCODING_FAILED", "Could not encode grayscale result", True)
    return result.tobytes()


def _publish_retry(
    channel: pika.adapters.blocking_connection.BlockingChannel,
    config: dict[str, Any],
    body: bytes,
    properties: pika.BasicProperties,
    failure_code: str,
) -> None:
    previous_headers = properties.headers or {}
    headers = dict(previous_headers)
    retry_count = headers.get("x-worker-retry-count", 0)
    max_retries = config.get("transport_max_retries", MAX_TRANSPORT_RETRIES)
    if type(retry_count) is not int or retry_count < 0:
        destination = config["dead_letter_queue"]
        headers["x-worker-dead-letter-reason"] = "INVALID_TRANSPORT_RETRY_COUNT"
        retry_count = 0
        headers["x-worker-retry-count"] = retry_count
    elif retry_count >= max_retries:
        destination = config["dead_letter_queue"]
        headers["x-worker-dead-letter-reason"] = failure_code
    else:
        retry_count += 1
        destination = config["retry_queue"]
        headers["x-worker-retry-count"] = retry_count

    channel.basic_publish(
        exchange="",
        routing_key=destination,
        body=body,
        properties=pika.BasicProperties(
            content_type="application/json",
            delivery_mode=pika.DeliveryMode.Persistent,
            message_id=properties.message_id,
            correlation_id=properties.correlation_id,
            headers=headers,
        ),
        mandatory=True,
    )
    _json_log(
        "transport_retry_scheduled" if destination == config["retry_queue"] else "transport_retry_dead_lettered",
        retry_count=retry_count,
        failure_code=failure_code,
        message_id=properties.message_id,
    )


def _consume_message(
    channel: pika.adapters.blocking_connection.BlockingChannel,
    method: pika.spec.Basic.Deliver,
    properties: pika.BasicProperties,
    body: bytes,
    config: dict[str, Any],
) -> None:
    try:
        message = validate_message(body, properties.message_id)
    except (ValueError, TypeError) as exc:
        identity = invalid_message_identity(body)
        if identity is None:
            _json_log("invalid_message", error=str(exc))
            channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
            return
        job_id, tenant_id = identity
        try:
            failure = _json_call(
                config,
                f"/internal/worker/v1/jobs/{job_id}/failure",
                "POST",
                {
                    "code": "INVALID_PROCESSING_MESSAGE",
                    "message": str(exc)[:1000],
                    "retryable": False,
                },
                tenant_id,
            )
        except WorkerApiUnavailable as api_error:
            _json_log("invalid_message_callback_unavailable", error=str(api_error), job_id=job_id)
            _publish_retry(channel, config, body, properties, "INVALID_MESSAGE_CALLBACK_UNAVAILABLE")
            channel.basic_ack(delivery_tag=method.delivery_tag)
            return
        except WorkerApiError as api_error:
            _json_log(
                "invalid_message_callback_rejected",
                error=str(api_error),
                job_id=job_id,
                tenant_id=tenant_id,
            )
            channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
            return
        if failure.get("status") in ("COMPLETED", "CANCELLED"):
            channel.basic_ack(delivery_tag=method.delivery_tag)
        else:
            channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
        _json_log(
            "invalid_message",
            error=str(exc),
            job_id=job_id,
            status=failure.get("status"),
            tenant_id=tenant_id,
        )
        return

    job_id = message["jobId"]
    tenant_id = message["tenantId"]
    context = {
        "job_id": job_id,
        "tenant_id": tenant_id,
        "correlation_id": message["correlationId"],
    }
    try:
        start = _json_call(
            config,
            f"/internal/worker/v1/jobs/{job_id}/started",
            "POST",
            {
                "assetId": message["assetId"],
                "correlationId": message["correlationId"],
                "workerId": os.environ.get("WORKER_ID", "image-worker"),
            },
            tenant_id,
        )
    except WorkerApiUnavailable as exc:
        _json_log("api_unavailable_before_processing", error=str(exc), **context)
        _publish_retry(channel, config, body, properties, "API_UNAVAILABLE_BEFORE_PROCESSING")
        channel.basic_ack(delivery_tag=method.delivery_tag)
        return
    except WorkerApiError as exc:
        _json_log("invalid_worker_request", status=exc.status, **context)
        channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
        return

    status = start.get("status")
    if status in ("COMPLETED", "CANCELLED"):
        channel.basic_ack(delivery_tag=method.delivery_tag)
        _json_log("terminal_delivery_acknowledged", status=status, **context)
        return
    if status in ("FAILED", "DEAD_LETTER"):
        channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
        _json_log("terminal_delivery_dead_lettered", status=status, **context)
        return
    if status != "PROCESSING":
        _publish_retry(channel, config, body, properties, "UNEXPECTED_PROCESSING_STATE")
        channel.basic_ack(delivery_tag=method.delivery_tag)
        _json_log("unexpected_start_state_retried", status=status, **context)
        return

    attempt = int(start.get("attempts", 0))
    try:
        delay = config["test_processing_delay_seconds"]
        if delay > 0:
            time.sleep(delay)
        if job_id == config["test_fail_job_id"] and attempt <= config["test_fail_first_attempts"]:
            raise ProcessingFailure("TEST_INJECTED_FAILURE", "Configured integration-test failure", True)

        try:
            source, source_headers = _api_request(
                config,
                f"/internal/worker/v1/jobs/{job_id}/source",
                tenant_id=tenant_id,
            )
        except WorkerApiError as exc:
            if exc.status == 404:
                raise ProcessingFailure("SOURCE_ASSET_MISSING", "Source asset was not found", True) from exc
            raise
        if len(source) > MAX_SOURCE_BYTES:
            raise ProcessingFailure("SOURCE_SIZE_INVALID", "Source exceeds 20 MiB", False)
        expected_sha256 = source_headers.get("X-Asset-Sha256", "")
        actual_source_sha256 = hashlib.sha256(source).hexdigest()
        if not expected_sha256 or actual_source_sha256 != expected_sha256:
            raise ProcessingFailure("SOURCE_CHECKSUM_MISMATCH", "Source checksum verification failed", True)
        if message["operation"] != "test.grayscale":
            raise ProcessingFailure("UNSUPPORTED_OPERATION", "Only test.grayscale is enabled in P0", False)

        derivative = _process_grayscale(source)
        derivative_sha256 = hashlib.sha256(derivative).hexdigest()
        _api_request(
            config,
            f"/internal/worker/v1/jobs/{job_id}/complete",
            "POST",
            derivative,
            "image/png",
            tenant_id,
            {"X-Result-Sha256": derivative_sha256},
        )
        channel.basic_ack(delivery_tag=method.delivery_tag)
        _json_log(
            "job_completed",
            attempt=attempt,
            derivative_bytes=len(derivative),
            derivative_sha256=derivative_sha256,
            source_sha256=actual_source_sha256,
            **context,
        )
    except WorkerApiUnavailable as exc:
        _json_log("api_unavailable_during_processing", attempt=attempt, error=str(exc), **context)
        _publish_retry(channel, config, body, properties, "API_UNAVAILABLE_DURING_PROCESSING")
        channel.basic_ack(delivery_tag=method.delivery_tag)
    except WorkerApiError as exc:
        _json_log("api_rejected_worker_call", attempt=attempt, status=exc.status, **context)
        _publish_retry(channel, config, body, properties, "API_REJECTED_WORKER_CALL")
        channel.basic_ack(delivery_tag=method.delivery_tag)
    except ProcessingFailure as exc:
        _finish_failed_delivery(channel, method.delivery_tag, config, message, attempt, exc, body, properties)
    except Exception as exc:
        failure = ProcessingFailure("PROCESSING_EXCEPTION", str(exc)[:500], True)
        _finish_failed_delivery(channel, method.delivery_tag, config, message, attempt, failure, body, properties)


def _finish_failed_delivery(
    channel: pika.adapters.blocking_connection.BlockingChannel,
    delivery_tag: int,
    config: dict[str, Any],
    message: dict[str, Any],
    attempt: int,
    failure: ProcessingFailure,
    body: bytes,
    properties: pika.BasicProperties,
) -> None:
    job_id = message["jobId"]
    context = {
        "job_id": job_id,
        "tenant_id": message["tenantId"],
        "correlation_id": message["correlationId"],
    }
    try:
        result = _json_call(
            config,
            f"/internal/worker/v1/jobs/{job_id}/failure",
            "POST",
            {
                "code": failure.code,
                "message": str(failure)[:1000],
                "retryable": failure.retryable,
            },
            message["tenantId"],
        )
    except (WorkerApiUnavailable, WorkerApiError) as exc:
        _json_log("failure_callback_unavailable", attempt=attempt, error=str(exc), **context)
        _publish_retry(channel, config, body, properties, "FAILURE_CALLBACK_UNAVAILABLE")
        channel.basic_ack(delivery_tag=delivery_tag)
        return

    if result.get("status") == "RETRYING" and result.get("retry") is True:
        _publish_retry(channel, config, body, properties, "JOB_RETRY")
        channel.basic_ack(delivery_tag=delivery_tag)
        _json_log("job_retry_scheduled", attempt=attempt, code=failure.code, **context)
        return
    channel.basic_nack(delivery_tag=delivery_tag, requeue=False)
    _json_log(
        "job_failed_and_dead_lettered",
        attempt=attempt,
        code=failure.code,
        status=result.get("status"),
        **context,
    )


def consume_forever(stop: threading.Event) -> None:
    backoff_seconds = 1
    while not stop.is_set():
        connection: pika.BlockingConnection | None = None
        try:
            config = _config()
            credentials = pika.PlainCredentials(config["rabbit_user"], config["rabbit_password"])
            connection = pika.BlockingConnection(
                pika.ConnectionParameters(
                    host=config["rabbit_host"],
                    port=config["rabbit_port"],
                    virtual_host=config["rabbit_vhost"],
                    credentials=credentials,
                    heartbeat=30,
                    blocked_connection_timeout=20,
                    connection_attempts=1,
                    socket_timeout=5,
                )
            )
            channel = connection.channel()
            channel.queue_declare(config["dead_letter_queue"], durable=True)
            channel.queue_declare(
                config["retry_queue"],
                durable=True,
                arguments={
                    "x-message-ttl": config["retry_delay_ms"],
                    "x-dead-letter-exchange": "",
                    "x-dead-letter-routing-key": config["queue"],
                },
            )
            channel.queue_declare(
                config["queue"],
                durable=True,
                arguments={
                    "x-dead-letter-exchange": "",
                    "x-dead-letter-routing-key": config["dead_letter_queue"],
                },
            )
            channel.confirm_delivery()
            channel.basic_qos(prefetch_count=1)
            channel.basic_consume(
                queue=config["queue"],
                on_message_callback=lambda ch, method, props, body: _consume_message(
                    ch, method, props, body, config
                ),
                auto_ack=False,
            )
            consumer_ready.set()
            backoff_seconds = 1
            _json_log("consumer_connected", queue=config["queue"])
            channel.start_consuming()
        except Exception as exc:
            consumer_ready.clear()
            if not stop.is_set():
                logger.exception("RabbitMQ consumer stopped; reconnecting")
                stop.wait(backoff_seconds)
                backoff_seconds = min(backoff_seconds * 2, 30)
        finally:
            consumer_ready.clear()
            if connection is not None and connection.is_open:
                try:
                    connection.close()
                except Exception:
                    logger.exception("Could not close RabbitMQ connection cleanly")


@asynccontextmanager
async def lifespan(_: FastAPI):
    stop_event.clear()
    consumer = threading.Thread(target=consume_forever, args=(stop_event,), daemon=True)
    consumer.start()
    yield
    stop_event.set()
    consumer.join(timeout=2)


app = FastAPI(title="HumanCraft Image Worker", version="0.2.0-P0", lifespan=lifespan)


@app.get("/health")
def health() -> dict[str, str]:
    return {
        "status": "UP",
        "service": "human-craft-image-worker",
        "python": os.environ.get("PYTHON_VERSION", "3.12"),
    }


@app.get("/ready")
def readiness() -> dict[str, str]:
    return {
        "status": "UP" if consumer_ready.is_set() else "DOWN",
        "service": "human-craft-image-worker",
        "consumer": "CONNECTED" if consumer_ready.is_set() else "DISCONNECTED",
    }
