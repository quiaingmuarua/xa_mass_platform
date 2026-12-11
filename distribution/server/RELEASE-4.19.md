# XA Mass 4.19 standalone LLM Worker

The new `xa-mass-llm-worker-host-4.19.0.zip` runs independently against an
existing Chat-enabled Runtime. Install the Host and both matching linux/amd64
Provider image archives **only on the Worker machine**. Its single Java process
uses its private configuration to register the two 0.6B replicas and one 1.7B
replica. Preview requires no release change, activation receipt or restart.

```sh
gh release download v4.19.0 -R quiaingmuarua/xa_mass_platform \
  -p 'xa-mass-llm-worker-host-*' -p 'xa-mass-chat-provider-*'
sha256sum -c *.sha256
unzip xa-mass-llm-worker-host-4.19.0.zip
cd xa-mass-llm-worker-host-4.19.0
sudo python3 install.py --runtime https://workers-staging.xamass.net \
  --host-key chat-reference-gcp-clone --gateway-credential-file /secure/gateway.json
```

Use Java 21, Docker Engine, Compose v2 and systemd. The two Providers bind to
127.0.0.1 on ports 8080 and 8081. The installer retains worker.json and gateway
credentials across installations. Read the three registered IDs in the Host's
status file and match a public turn's verified Worker ID with that list. Other
registered Workers remain eligible. Use normal systemd and Compose tools on
the Worker host for diagnostics.

The complete manual Proof packages the JAR from the verified Preview ZIP,
exports the two fixed model images, and consumes the exact release archives on
a fresh runner over HTTPS/WSS. Promotion checks the consumer evidence and
original producer attempts. The Runtime, SDK and Simulator remain separate
release assets. Publishing the Release does not deploy any component.
