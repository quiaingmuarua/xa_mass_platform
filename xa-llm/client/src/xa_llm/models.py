from dataclasses import dataclass, field


@dataclass(frozen=True)
class Catalog:
    enabled: bool
    models: tuple[str, ...]
    default_model: str


@dataclass(frozen=True)
class Event:
    type: str
    payload: dict = field(repr=False)

    @property
    def data(self) -> str | None:
        return self.payload["data"] if self.type == "data" else None


@dataclass(frozen=True)
class Result:
    turn_id: str
    message_id: str
    outcome: str
    reason: str | None
    worker_id: str | None
    provider: str | None
    chunks: int
    bytes: int
    sha256: str | None
    first_data_ms: int | None
    elapsed_ms: int
    trace: tuple[dict, ...]
    text: str = field(repr=False)
