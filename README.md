![Relay — Proxy for Windows, Linux and Android](docs/banner.png)

<p align="center">
  <a href="https://github.com/EnsixD/Relay/releases/download/v1.2.0/Relay-Setup-1.2.0.exe"><b>Windows</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases/download/v1.2.0/Relay-1.2.0-android.apk"><b>Android APK</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases/download/v1.2.0/relay-ai-1.2.0-1-x86_64.pkg.tar.zst"><b>Arch Linux</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases">Release notes</a>
</p>

# Relay

Use one HTTP, HTTPS or SOCKS5 proxy for the services you choose. Windows, Linux and Android share the same Go network core and workflow: enable the system proxy (with safe previous-settings restore on desktop), open apps or sites directly, or connect Telegram to the local SOCKS5 proxy.

<p align="center">
  <img src="docs/dark.png" width="46%" alt="Apps tab on Arch Linux in dark mode">
  &nbsp;
  <img src="docs/light.png" width="46%" alt="Apps tab on Arch Linux in light mode">
</p>

The desktop layout keeps the connection to the left of the app catalogue. On Android, use the bottom bar to switch between Apps, Web, Rules and Settings. Open **Settings → Appearance** to change the theme, accent and language. Blue, mint, lavender, rose, amber and teal each have a light and a dark variant. These choices take effect immediately and stay on this device.

## Connections

The Windows, Android and Linux releases use the same Go core for pinned Relay profiles. Update the server and clients together. Existing short `relay://v1/` links still work with the same server credentials. The new transport uses XTLS REALITY and four persistent WSS-MUX connections on TCP 443 by default. A short outage can be recovered while the server still has the session and both replay buffers fit. Longer outages and server restarts may interrupt downloads.

The connection check measures a real request via the proxy. Its latency includes the destination service and can vary by network. Apps that ignore the system proxy can still connect directly.

## Install

### Windows · x86-64

Run `Relay-Setup-1.2.0.exe` and import your proxy. The installer includes the native Windows app and its network core. The optional Discord Voice setting is independent of the proxy transport.

Since 1.1.1, Relay for Windows uses a local PAC script for compatible clients. It leaves the manual system proxy disabled and no longer sets global HTTP_PROXY or HTTPS_PROXY variables. Restart launchers that inherited old proxy settings. Upgrading once selects **All sites except exclusions** with Russian bypass enabled. You can switch back to **Selected services only** in Settings → Routing. Custom lists are retained.

Local destinations, known gaming domains and recognized game or launcher processes go direct. Russian zones and listed services also go direct when the bypass is enabled. Direct rules take precedence over forced proxy entries. These rules cover new requests from PAC-aware apps and the local HTTP/SOCKS listener. Apps with their own networking, unrecognized games and existing connections can behave differently.

Build the Windows core with `go build -o windows/publish/relay-net.exe .` so the Windows-specific client detection file is included. Check the packaged core with `dotnet run --project windows/tests -c Release -- windows/publish/relay-net.exe`.

### Arch Linux · x86-64

Download `relay-ai-1.2.0-1-x86_64.pkg.tar.zst` from [Releases](https://github.com/EnsixD/Relay/releases) and install it with `pacman`:

```sh
sudo pacman -U relay-ai-1.2.0-1-x86_64.pkg.tar.zst
```

Open **Relay** from the application menu or run `relay-ai`. The desktop app uses Electron 43, Python, GTK, dconf and Ayatana AppIndicator and bundles both x86-64 and ARM64 network cores.

### Android · 9 and newer

Relay 1.1 uses native Kotlin and Compose. Install the signed APK and grant the system proxy permission from an authorized computer. Earlier builds require the original signing key to update in place. Save your proxy link before switching signing keys.

```sh
adb install -r Relay-1.2.0-android.apk
adb shell pm grant ru.relay.app android.permission.WRITE_SECURE_SETTINGS
```

This optional permission allows changes to secure settings. Relay uses it for the Android HTTP proxy. Some manufacturers block the grant command. You can also install with `adb install -r -g Relay-1.2.0-android.apk` to grant all requested runtime and development permissions. Without ADB, use the displayed loopback HTTP address in Wi-Fi settings or use Telegram’s SOCKS5 integration.

Open **Add proxy**, paste the link or import a text file and choose **Check and save**. The **Android proxy** indicator appears when the system has accepted Relay. Existing proxy settings can prevent activation. **Apps** opens installed clients or Google Play. **Web** prefers Firefox and falls back to the system browser. Telegram opens a SOCKS5 confirmation when launched from Relay. Disable it in Telegram after disconnecting.

Disconnect before uninstalling or force-stopping the app. If the device still points to a stopped Relay instance, check the address with `adb shell settings get global http_proxy`. Only if that address belongs to Relay, clear it with `adb shell settings put global http_proxy :0`. Apps that ignore the Android proxy, including some UDP clients, keep their own networking.

**Settings → Connection** lets you copy or share a link. The Relay format packs a compatible IPv4 HTTPS profile into 105 characters, including the full certificate fingerprint. Paste it into **Add proxy** on another Relay 1.1 Android device. The URL option works with previous versions. Other proxy types use their native URL. Both formats contain credentials and should be treated as passwords.

## First connection

1. Choose **Add proxy**, paste the address and select the protocol. A URL prefix selects the protocol automatically.
2. Choose **Check and save**. Relay checks your public IP through the new proxy using ipify, with AWS Check IP as a fallback. If the check fails, the previous connection stays saved.
3. Pick a service. **Install** opens the official download page or store listing. Relay checks again after installation and changes the button to **Open** when it finds a compatible client.

| Accepted format | Example |
| --- | --- |
| Host and port | `proxy.example.org:8080` |
| Provider export | `proxy.example.org:8080:user:password` |
| URL | `socks5://user:password@proxy.example.org:1080` |

Use percent encoding for special characters in URL credentials. An IP check confirms connectivity to the proxy. It cannot verify access to every service.

### Linux behavior

- **System proxy** (enabled by default in **Settings → Proxy → Where to use**) applies Relay’s loopback proxy dynamically to GNOME/GTK (`dconf`), KDE (`kioslaverc`), Firefox `user.js` and a self-cleaning Fish terminal hook (`fish/conf.d/90-relay-proxy.fish` + `proxy.env`) while recording previous settings in a lease. Relay does not poison `systemd --user` or D-Bus with frozen `HTTP_PROXY` variables, so running GUI apps switch back instantly on disconnect or full app exit (`Ctrl+Q`, tray quit, or closing without tray) and even already-open Fish shells automatically drop Relay’s proxy vars on the next prompt/command.
- **Apps & Terminal** auto-detects installed desktop clients (including `/opt` and Flatpak) and terminal CLI tools (`Codex CLI`, `Claude Code`, `Antigravity CLI`, `Gemini CLI`) live and launches them directly with the local proxy. **Telegram** receives the local SOCKS5 link when **Telegram** is enabled in **Where to use**.
- **Web** opens chosen services or any custom URL in Firefox (falling back to `xdg-open`). Closing the window leaves the supervised `relay-net` core and tray icon running.
- **Discord Voice (zapret)** is an optional UDP bypass in **Where to use** when `nfqws`/`nfqws2` and `nftables` are installed.

### Disconnect and reconnect

**Disconnect** stops the local proxy and keeps your saved connection. The app remembers this choice after restart. **Connect** checks the saved proxy and resumes routing. In the Linux tray, **Disconnect and quit** also exits the window and tray. Firefox launched by Relay returns to a direct connection. Restart other clients to discard old proxy flags and disable SOCKS5 inside Telegram if needed. Other VPN clients can still route traffic independently.

### Routing

**Selected services only** routes supported service domains through the proxy. Other domains connect directly. **All sites except exclusions** sends requests through the proxy unless a rule says otherwise. Android starts in the latter mode. The Russian-sites switch includes .ru, .рф, .su and a curated domain list.

For **HAPP rules**, paste a `happ://routing/onadd/` link or load a JSON profile, then choose **Apply**. Relay reads Direct, Proxy and Block lists. GeoSite and GeoIP groups require matching databases. Use trusted profile URLs. The built-in RoscomVPN preset contains routing references only. It does not provide a proxy subscription.

Manual proxy entries take priority over manual direct entries, followed by optional AI and social overrides, profile rules and built-in exclusions. Some profile dialects and advanced rule modifiers are unsupported. DNS and VPN settings are not imported. IP-based matching can use local DNS. After editing rules, restart open clients.

### Your own VPS · Linux only

**My VPS** installs a separate authenticated HTTPS proxy on a Linux server you control. You need SSH, systemd, OpenSSL, tar, x86-64 or ARM64, and an accessible TCP port. The installer does not open firewall ports.

1. Enter the server address, login and ports. Select an SSH key, agent or password.
2. Verify the host fingerprint against your provider’s console before confirming installation.
3. Relay installs the service, saves the certificate locally and closes SSH. Traffic then uses HTTPS. If the initial check fails, correct server reachability and choose **Reconnect existing server**.

The remote service is named `relay-ai-proxy.service`. A user service may need lingering. The generated certificate lasts 730 days and has no automatic renewal. Removing the local profile does not uninstall the service. See the [Linux guide in Russian](docs/linux-ru.md) for shutdown and storage details. Keep a backup of your credentials before deleting the profile.

### Move a VPS connection to Android

On Linux, open **Settings → Copy VPS link** after installing a proxy. The link contains your proxy password and the SHA-256 fingerprint of the server certificate. Keep it private. On Android, paste the complete line into **Add proxy → Check and save**. The Go core uses the fingerprint and the shared credential to authenticate the REALITY session. Older links containing the full certificate are still accepted. HTTPS sites still use the Android system trust store.

Relay restricts the selected private SSH key to owner-only access if necessary. Select a regular file you own, without the .pub suffix. Verify the SSH fingerprint independently before deployment.

## Privacy and limitations

- No VPN interface, root-level network routing or system DNS changes. Clients and extensions can ignore proxy flags. UDP calls and some sign-in flows may require separate support.
- Only use trusted proxies. Ordinary HTTP and SOCKS5 do not encrypt the proxy connection. HTTPS site traffic still uses TLS.
- Linux stores credentials in private files under `~/.config/relay-ai` with mode 0600. Android encrypts saved credentials with Android Keystore. Do not share configuration files.
- Other processes on the same device can reach the loopback proxy. Android sites use the selected browser’s session.

## Build from source

Install Go 1.27.5 or a compatible newer toolchain, Python 3 and the Arch build tools. The Arch packaging script archives the current Git commit.

```sh
git clone https://github.com/EnsixD/Relay.git
cd Relay
./packaging/build.sh
```

For Android, install JDK 21, Android SDK platform 36 and Build Tools 36. Set ANDROID_HOME and provide a signing key with alias relay. The application, Compose components and networking code live in separate app, design and network modules.

```sh
python3 packaging/build_core.py --target android
export RELAY_KEYSTORE=/absolute/path/to/your-keystore.p12
read -rs -p "Keystore password " RELAY_STORE_PASSWORD
export RELAY_STORE_PASSWORD
cd android
./gradlew :app:assembleRelease
unset RELAY_STORE_PASSWORD
```

The build produces `android/app/build/outputs/apk/release/app-release.apk`. The release must include librelaynet.so for arm64-v8a, armeabi-v7a and x86_64. The Java fallback alone cannot connect to a REALITY server. A locally signed APK cannot update an installation signed by a different key.

### Check Android link compatibility

Run the standalone checks from the repository root with a JDK.

~~~sh
javac -d android/build/checks android/network/src/main/java/ru/relay/app/ProxyLink.java android/checks/LinkCheck.java
java -cp android/build/checks ru.relay.app.LinkCheck
~~~

## License and credits

Copyright © 2026 EnsixD. Relay is source-available under the [PolyForm Noncommercial License 1.0.0](LICENSE). Commercial use requires separate permission from the rights holder.

Third-party code and service marks remain subject to their own terms. See [icon sources](icons/SOURCES.md) and [third-party notices](NOTICE.md).
