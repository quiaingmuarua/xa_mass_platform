# Console Chat browser acceptance

This caller opens the real Preview in Chromium, sends turns through two independent Java Workers
and checks the credentials and context actually received by the fake HTTP model. It holds the first
reply, switches conversations before releasing it, and verifies the returned Worker ID and output
digest. It then pauses the first Worker and checks that the second answers the follow-up with the
first conversation's history. The browser also exercises cancellation, an upstream error, an
incomplete upstream response, route changes, refresh and logout.

From the repository root, prepare the source staging and browser dependencies:

```shell
./gradlew :distribution:server:verifyPreviewArchive
python -m pip install -r integrations/chat-preview/requirements.txt
python -m playwright install chromium
python integrations/chat-preview/run_browser.py --output integrations/chat-preview/build/source
```

The candidate producer uses `--smoke` on its staging directory for a gated browser turn.
For the full ZIP proof, pass `--root <extracted-preview-root>` and a separate output directory.
Each invocation owns its Runtime, upstream, Workers, browser and an isolated Redis instance.
Use a local `redis-server` executable or pass `--redis-image redis:7.4.10` to start a disposable
loopback-only container. CI uses the shared, verified Preview candidate and the container option.

Command observation starts before Preview startup. A Lua script creates and immediately deletes
a positive-control value assembled from two fragments. Successful observation of the inner write
establishes coverage of transient data. A final ordered fence closes the observation after shutdown.
The summary contains stage verdicts, Worker identities and marker hit counts. Prompts, replies,
upstream errors, credentials and raw Redis commands stay out of the artifact. This evidence covers
the tested paths to the local fake upstream.
