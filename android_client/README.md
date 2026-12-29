# mole — Android client

Native Android client for the mole servers (Python or C++). Same MQTT protocol as `client.py`.

- **Automatic discovery** — subscribes to `shell/+/presence` while the main screen is open; devices appear/disappear live.
- **Persistent settings** — broker host, port, TLS (optionally accepting self-signed certs), username/password, font size, mole PS1.
- **Terminal** — xterm.js (bundled, works offline) in a WebView, with an extra-keys bar (ESC, CTRL, ALT, TAB, arrows, ^C…, A−/A+).
- Connects over plain MQTT/TCP or TLS (port 1883 by default for both) — no WebSockets listener needed on the broker.

## Build

```bash
# requires Android SDK (platform 35, build-tools 35) and JDK 17+
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release.apk (signed with the debug key)
```

On back, the app asks whether to just disconnect (the remote shell keeps running, like `client.py`)
or terminate the session (sends `exit`).
