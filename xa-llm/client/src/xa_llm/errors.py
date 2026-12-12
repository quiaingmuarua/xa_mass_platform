"""Exceptions contain no request headers, prompts or upstream response bodies."""


class ClientError(Exception):
    """Base class for client failures."""


class ConfigurationError(ClientError):
    """Invalid configuration or request input."""


class AdmissionError(ClientError):
    """The Runtime returned a non-success HTTP status."""

    def __init__(self, status: int, *, message_id_present: bool = False):
        self.status = status
        self.message_id_present = message_id_present
        super().__init__(f"Runtime returned HTTP {status}")


class TransportError(ClientError):
    """Network failure. A submitted turn may have been accepted."""


class ProtocolError(ClientError):
    """The response cannot establish a valid terminal verdict."""
