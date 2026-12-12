import http.client
import ipaddress
import json
import os
import time
import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from urllib.parse import urlsplit

from .errors import AdmissionError, ConfigurationError, ProtocolError, TransportError
from .models import Catalog, Event, Result
from .stream import check, decode, events, identifier


def _origin(base_url):
    try:
        if not isinstance(base_url, str) or not all(33 <= ord(c) <= 126 for c in base_url):
            raise ValueError
        url = urlsplit(base_url)
        host = url.hostname
        if (not host or url.username is not None or url.path not in ("", "/") or url.query or url.fragment
                or url.port == 0 or "\\" in base_url or "%" in host):
            raise ValueError
        if url.scheme == "https":
            return http.client.HTTPSConnection, host, url.port
        if url.scheme == "http":
            address = "127.0.0.1" if host == "localhost" else host
            if ipaddress.ip_address(address).is_loopback:
                return http.client.HTTPConnection, address, url.port
    except ValueError:
        pass
    raise ConfigurationError("Provide an HTTPS Runtime origin or loopback HTTP origin")


def _payload(messages, model):
    if not isinstance(messages, (list, tuple)) or not 1 <= len(messages) <= 17 or len(messages) % 2 == 0:
        raise ConfigurationError("Expected up to eight completed pairs followed by a user message")
    total = 0
    for index, message in enumerate(messages):
        role = "assistant" if index % 2 else "user"
        if (not isinstance(message, dict) or set(message) != {"role", "content"} or message["role"] != role
                or not isinstance(message["content"], str) or not message["content"].strip()):
            raise ConfigurationError("Expected alternating user and assistant text")
        try:
            size = len(message["content"].encode("utf-8"))
        except UnicodeError:
            raise ConfigurationError("Invalid Unicode message") from None
        total += size
        if total > 32768 or (role == "user" and size > 4096):
            raise ConfigurationError("Message exceeds the Chat UTF-8 byte limit")
    body = {"messages": messages}
    if model is not None:
        if not identifier(model):
            raise ConfigurationError("Expected a model ID from the catalog")
        body["model"] = model
    return json.dumps(body, ensure_ascii=False).encode("utf-8")


class Client:
    """One immutable target and credential. Each operation gets its own connection."""

    def __init__(self, base_url: str, api_key: str):
        self._connection, self._host, self._port = _origin(base_url)
        if not isinstance(api_key, str) or not api_key or not all(33 <= ord(c) <= 126 for c in api_key):
            raise ConfigurationError("Provide a valid XA Mass API key")
        self._key = api_key

    @classmethod
    def from_env(cls):
        return cls(os.environ.get("XA_MASS_BASE_URL"), os.environ.get("XA_MASS_API_KEY"))

    @contextmanager
    def _request(self, method, path, data=None):
        # http.client performs neither automatic redirects nor automatic POST retries.
        conn = self._connection(self._host, self._port, timeout=3 if method == "DELETE" else 25)
        headers = {"Authorization": "Bearer " + self._key, "Accept": "application/json"}
        if method == "POST":
            headers.update({"Content-Type": "application/json", "Accept": "text/event-stream"})
        try:
            conn.request(method, "/api/v1/chat/" + path, body=data, headers=headers)
            with conn.getresponse() as response:
                if response.status != (204 if method == "DELETE" else 200):
                    raise AdmissionError(response.status, message_id_present=bool(response.getheader("X-XA-Message-Id")))
                yield response
        except TimeoutError:
            raise TransportError("Runtime connection timed out") from None
        except (OSError, http.client.HTTPException):
            raise TransportError("Runtime connection failed or was interrupted") from None
        finally:
            conn.close()

    def models(self) -> Catalog:
        with self._request("GET", "catalog") as response:
            check(response.headers.get_content_type() == "application/json", "Expected a JSON catalog")
            raw = response.read(65537)
            check(len(raw) <= 65536, "Catalog too large")
            value = decode(raw)
        models = value.get("models")
        check(type(value.get("enabled")) is bool and isinstance(models, list) and all(map(identifier, models))
              and value.get("defaultModel") in models, "Invalid model catalog")
        return Catalog(value["enabled"], tuple(models), value["defaultModel"])

    def infer(self, messages: list[dict[str, str]], model: str | None = None) -> "Turn":
        """Create a one-shot turn. Entering the context submits it with a fresh UUID."""
        return Turn(self, _payload(messages, model))

    def cancel(self, turn_id: str | uuid.UUID) -> None:
        """Request Stop. Only the original stream can confirm the outcome."""
        try:
            identity = str(uuid.UUID(str(turn_id)))
        except ValueError:
            raise ConfigurationError("Expected a turn UUID") from None
        with self._request("DELETE", "turns/" + identity):
            pass


class Turn:
    def __init__(self, client: Client, body: bytes):
        self.turn_id = str(uuid.uuid4())
        self.message_id: str | None = None
        self.result: Result | None = None
        self._client = client
        self._body = body
        self._reader = None

    def __enter__(self):
        if self._reader is not None:
            raise RuntimeError("A turn can be submitted only once")
        self._reader = self._read()
        next(self._reader)
        return self

    def _read(self):
        start = time.monotonic()
        with self._client._request("POST", "turns/" + self.turn_id, self._body) as response:
            check(response.headers.get_content_type() == "text/event-stream", "Expected an SSE reply")
            self.message_id = response.getheader("X-XA-Message-Id")
            check(identifier(self.message_id), "Missing or invalid admitted message ID")
            yield  # Return control after admission, even before the first data frame.
            yield from events(response, self, start)

    def __iter__(self) -> Iterator[Event]:
        if self._reader is None:
            raise RuntimeError("Use 'with client.infer(...) as turn' to submit the request")
        return self._reader

    def cancel(self) -> None:
        self._client.cancel(self.turn_id)

    def __exit__(self, exc_type, exc_value, traceback):
        self._reader.close()
