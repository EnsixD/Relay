![Relay — Proxy for Windows, Linux and Android](docs/banner.png)

<p align="center">
  <a href="https://github.com/EnsixD/Relay/releases/download/v1.2.3/Relay-Setup-1.2.3.exe"><b>Windows</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases/download/v1.2.3/Relay-1.2.3-android.apk"><b>Android APK</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases/download/v1.2.3/relay-ai-1.2.3-1-x86_64.pkg.tar.zst"><b>Arch Linux</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases">Release notes</a>
</p>

# Relay

Use one HTTP, HTTPS or SOCKS5 proxy for compatible apps and sites. Windows, Linux and Android share the same Go network core and workflow: enable the system proxy (with safe previous-settings restore on desktop), open apps or sites directly, or connect Telegram to the local SOCKS5 proxy.

<p align="center">
  <img src="docs/dark.png" width="46%" alt="Apps tab on Arch Linux in dark mode">
  &nbsp;
  <img src="docs/light.png" width="46%" alt="Apps tab on Arch Linux in light mode">
</p>

Use the desktop sidebar or the Android bottom bar to switch between Home, Apps, Web and Settings. Home shows your connection and up to five shortcuts. Select the pencil beside Quick access to change them. Open **Settings → Appearance** to change the theme, accent and language. Blue, mint, lavender, rose, amber and teal each have a light and a dark variant. These choices take effect immediately and stay on this device.

## Connections

The Windows, Android and Linux releases use the same Go core for pinned Relay profiles. Update the server and clients together. Existing short `relay://v1/` links still work with the same server credentials. The new transport uses XTLS REALITY and four persistent WSS-MUX connections on TCP 443 by default. A short outage can be recovered while the server still has the session and both replay buffers fit. Longer outages and server restarts may interrupt downloads.

The connection check measures a real request via the proxy. Its latency includes the destination service and can vary by network. Apps that ignore the system proxy can still connect directly.

## Install

### Windows · x86-64

Run `Relay-Setup-1.2.3.exe` and import your proxy. The installer includes the native Windows app and its network core. The optional Discord Voice setting is independent of the proxy transport.

Relay sets the Windows system proxy, PAC and user proxy environment while connected. This lets compatible apps and CLI backends start from Explorer or a new terminal. Fully restart Codex, Antigravity and other apps after switching connections if they cache their environment. On disconnect Relay restores values it still owns.

For **Facebook and Messenger**, Relay keeps all Meta domains and verified Meta IP ranges on the proxy at all times (never bypassed by game rules or exclusions). With **Settings → Connection → Facebook & Messenger (all apps)** enabled (on by default), the elevated WinDivert helper also grants AppContainer loopback exemption to installed Microsoft Store Facebook/Messenger apps and intercepts raw outbound Meta TCP and QUIC UDP 443 traffic (no full-device tunnel) so native messaging always routes through Relay.

Windows and Arch Linux check the client process, known game directories and local game SDK files when the client socket is identifiable. All three builds share the exclusions in `direct-domains.json`.

Build the Windows core with `go build -o windows/publish/relay-net.exe .` so the Windows-specific client detection file is included. Check the packaged core with `dotnet run --project windows/tests -c Release -- windows/publish/relay-net.exe`.

### Arch Linux · x86-64

Download the Arch package from [Releases](https://github.com/EnsixD/Relay/releases) and install it with `pacman`:

```sh
sudo pacman -U relay-ai-1.2.3-1-x86_64.pkg.tar.zst
```

Open **Relay** from the application menu or run `relay-ai`. Enable **Settings → Connection → TCP redirection** in the Arch package to cover new TCP connections from open apps that ignore desktop settings. This requires nftables and polkit. The desktop app uses Electron 43, Python, GTK, dconf and Ayatana AppIndicator and bundles both x86-64 and ARM64 network cores.

### Android · 9 and newer

Install the signed APK over the previous version. Android 10+ uses a local proxy profile (`setHttpProxy`) paired with scoped Meta-only routing (verified Meta IPv4/IPv6 ranges + QUIC UDP 443 fallback, with no `0.0.0.0/0` full-device tunnel) so both proxy-aware apps and native Facebook/Messenger messaging always work through Relay. Android 9 requires the optional ADB permission.

```sh
adb install -r Relay-1.2.3-android.apk
adb shell pm grant ru.relay.app android.permission.WRITE_SECURE_SETTINGS
```

The optional ADB permission enables the global proxy when no apps are excluded. Android 10+ requires consent for the local profile when app exclusions are in use. The profile uses Android’s VPN slot and displays its icon.

**Settings → Routing → Apps** lists installed packages in your Android profile, including system components. Relay uses QUERY_ALL_PACKAGES for local discovery. Relay selects newly detected games, launchers and payment apps automatically. A manual opt-out survives restarts and reinstalls of the excluded app. New selections move to the top without moving the current view. Tap **Done** and **Save changes**. Explicit proxies configured inside other apps, including Telegram SOCKS5, must be disabled there separately.

On Home, tap **Paste from clipboard** or **Enter manually**. You can also use **Import file** in the editor. Tap **Check and save**. The **Android proxy** indicator appears when the system has accepted Relay. Existing proxy settings can prevent activation. **Apps** opens installed clients or Google Play. **Web** prefers Firefox and falls back to the system browser. Telegram opens a SOCKS5 confirmation when launched from Relay. Disable it in Telegram after disconnecting.

Disconnect before uninstalling or force-stopping the app. If the device still points to a stopped Relay instance, check the address with `adb shell settings get global http_proxy`. Only if that address belongs to Relay, clear it with `adb shell settings put global http_proxy :0`. Apps that ignore the Android proxy, including some UDP clients, keep their own networking.

Tap the proxy name on Home, then **Share saved profile** to copy or share a link. The Relay format packs a compatible IPv4 HTTPS profile into 105 characters, including the full certificate fingerprint. On another Android device, choose **Paste from clipboard** in Relay. The URL option works with previous versions. Other proxy types use their native URL. Both formats contain credentials and should be treated as passwords.

## First connection

1. On Home, choose **Paste from clipboard** or **Enter manually** and select the protocol. A URL prefix selects the protocol automatically.
2. Choose **Check and save** or **Save and connect** on Windows. Relay checks your public IP through the new proxy using ipify, with AWS Check IP as a fallback. If the check fails, the previous connection stays saved.
3. Pick a service. **Install** opens the official download page or store listing. Relay checks again after installation and changes the button to **Open** when it finds a compatible client.

| Accepted format | Example |
| --- | --- |
| Host and port | `proxy.example.org:8080` |
| Provider export | `proxy.example.org:8080:user:password` |
| URL | `socks5://user:password@proxy.example.org:1080` |

Use percent encoding for special characters in URL credentials. An IP check confirms connectivity to the proxy. It cannot verify access to every service.

### Linux behavior

- **System proxy** applies Relay to GNOME, KDE and Firefox, fills unset systemd user proxy variables and maintains the Fish shell hook. New processes can inherit the proxy. Restart apps that cache the environment after connecting or disconnecting.
- **TCP redirection** uses a temporary nftables table scoped to the current user. This mode avoids adding static proxy environment variables. A separate systemd slice keeps Relay connections outside the redirect. It leaves local networks, TCP port 53 and non-Meta UDP alone, while rejecting UDP 443 exclusively for verified Meta IPv4/IPv6 prefixes (`icmpx port-unreachable`) so Facebook and Messenger QUIC traffic immediately falls back to proxied TCP. Existing direct streams keep their original path. Disconnect closes Relay streams and removes the redirect.
- **Apps & Terminal** auto-detects installed desktop clients (including `/opt` and Flatpak) and terminal CLI tools (`Codex CLI`, `Claude Code`, `Antigravity CLI`, `Gemini CLI`) live and launches them directly with the local proxy. **Telegram** receives the local SOCKS5 link when **Telegram** is enabled in **Settings → Connection**.
- **Web** opens chosen services or any custom URL in Firefox (falling back to `xdg-open`). Closing the window leaves the supervised `relay-net` core and tray icon running.
- **Discord Voice (zapret)** is an optional UDP bypass in **Settings → Connection** when `nfqws`/`nfqws2` and `nftables` are installed.

### Disconnect and reconnect

**Disconnect** stops the local proxy and keeps your saved connection. The app remembers this choice after restart. **Connect** checks the saved proxy and resumes routing. In the Linux tray, **Disconnect and quit** also exits the window and tray. Relay restores the previous system settings it still owns. An existing system proxy can become active again. If a client cached the old proxy address, restart it from a fresh terminal or the system launcher. Disable manually saved SOCKS5 settings inside Telegram separately. Other VPN clients can still route traffic independently.

### Routing

Relay sends compatible traffic through the proxy by default. Russian domain zones, listed Russian services, game and launcher domains, and your own exclusions go direct. Facebook and Messenger domains and verified Meta IP ranges always route through the proxy and are never bypassed by game rules. Add extra domains in **Settings → Rules** on desktop or **Settings → Routing → Websites** on Android. Subdomains are included. No external routing profile is needed. A shared suffix list and local-address rules cover all three clients. Only full domain labels match. Steam, Epic Games, VK Play and Lesta Games are among the game exclusions. Unknown domains use the proxy. Encrypted or missing server names can limit domain detection for redirected connections.

### Your own VPS · Linux only

**My VPS** installs a separate authenticated HTTPS proxy on a Linux server you control. You need SSH, systemd, OpenSSL, tar, x86-64 or ARM64, and an accessible TCP port. The installer does not open firewall ports.

1. Enter the server address, login and ports. Select an SSH key, agent or password.
2. Verify the host fingerprint against your provider’s console before confirming installation.
3. Relay installs the service, saves the certificate locally and closes SSH. Traffic then uses HTTPS. If the initial check fails, correct server reachability and choose **Reconnect existing server**.

The remote service is named `relay-ai-proxy.service`. A user service may need lingering. The generated certificate lasts 730 days and has no automatic renewal. Removing the local profile does not uninstall the service. See the [Linux guide in Russian](docs/linux-ru.md) for shutdown and storage details. Keep a backup of your credentials before deleting the profile.

### Move a VPS connection to Android

On Linux, select the pencil beside the proxy name on Home, then choose **Relay → Copy**. The link contains your proxy password and the SHA-256 fingerprint of the server certificate. Keep it private. On Android, choose **Paste from clipboard**, then **Check and save**. The Go core uses the fingerprint and the shared credential to authenticate the REALITY session. Older links containing the full certificate are still accepted. HTTPS sites still use the Android system trust store.

Relay restricts the selected private SSH key to owner-only access if necessary. Select a regular file you own, without the .pub suffix. Verify the SSH fingerprint independently before deployment.

## Privacy and limitations

- The optional Arch mode redirects TCP locally. Relay leaves system DNS settings unchanged. Android app exclusions require a local VPN profile. Clients can ignore proxy flags. UDP calls and some sign-in flows may require separate support.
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
