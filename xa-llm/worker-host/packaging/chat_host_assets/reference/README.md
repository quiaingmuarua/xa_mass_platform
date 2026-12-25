# Optional dual Qwen reference deployment

Download the Host ZIP, the two matching Provider archives and their SHA-256
sidecars from the same Release onto the Worker machine. Check the sidecars
with `sha256sum -c *.sha256`, then unzip the Host alongside the archives.
The machine needs Java 21, Python 3, Docker Engine, Compose v2 and systemd.

Use a dedicated Provider account with an explicit `chat-workers` grant and no Project
grants. Configure the Runtime and Worker gateway for Provider admission to
`chat-workers`. Reserve a stable `CHAT_HOST_KEY`. Store one Provider key in a
private UTF-8 file outside the kit. Back up existing private files and stop
the service before replacing an installation.

The first install prepares two loopback instances under the Host-addressed
`qwen-host` definition at revision 1. Register that definition with
`authentication=none` and identity mappings for `qwen3-0.6b` and
`qwen3-1.7b` before use. A different topology needs its own reviewed file.

```sh
sudo python3 reference/install.py --runtime https://workers.example.com \
  --host-key "${CHAT_HOST_KEY:?Set a unique stable Host name}" \
  --provider-access-key-file /secure/provider.key
```

The installer prepares the two containers, JAR, unit and private files.
It leaves service startup to the operator. It stores the Provider credential
in `/etc/xa-mass-llm-worker/provider.key` with mode 0640 for root and the
service group. A repeat install retains the approved configuration and
registration coordinates. Supply a new file only for a same-account rotation.

```sh
sudo java -jar /opt/xa-mass-llm-worker/llm-worker.jar \
  --config /etc/xa-mass-llm-worker/worker.json --check --channel-review
# Approve each local reference for this Provider user and Host before starting.
sudo systemctl enable --now xa-mass-llm-worker.service
```

Verify both channels, the three connected inference replicas and a controlled
personal-key call at the Runtime. The status file alone only records local
observations. The reference installation uses a root-managed file. A Host
with online management needs a service-writable directory and both Provider
groups as described in the Host README.
