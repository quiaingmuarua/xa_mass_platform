# XA Mass standalone Chat Worker Host

Download the Host ZIP, the two matching Provider archives and their SHA-256
sidecars from the same Release onto the Worker machine. Check the sidecars
with `sha256sum -c *.sha256`, then unzip the Host alongside the archives.
The machine needs Java 21, Python 3, Docker Engine, Compose v2 and systemd.

From the extracted directory, run the installer once with the existing trusted
Worker gateway address and a private Basic credential file containing `keyId`
and `secret`.

```sh
sudo python3 install.py --runtime https://workers-staging.xamass.net \
  --host-key chat-reference-gcp-clone --gateway-credential-file /secure/gateway.json
```

This starts two loopback Providers and one systemd service on this machine.
The Host registers directly with the Runtime over HTTPS/WSS. Use
`systemctl status xa-mass-llm-worker` for the process and
`/run/xa-mass-llm-worker/status.json` for its three replica IDs.
After downloading a later Release, run `sudo python3 install.py` in its
extracted directory. The configuration and registration keys in
`/etc/xa-mass-llm-worker/worker.json` are preserved.
