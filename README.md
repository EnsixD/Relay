![Relay — Per-app proxy for Linux and Android](docs/banner.png)

<p align="center">
  <a href="https://github.com/EnsixD/Relay/releases/latest/download/Relay-Android.apk"><b>Download Android APK</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases/latest/download/relay-ai-1.0.2-1-x86_64.pkg.tar.zst"><b>Download Arch Linux package</b></a> &nbsp; · &nbsp;
  <a href="https://github.com/EnsixD/Relay/releases">Release notes</a>
</p>

# Relay

Use one HTTP, HTTPS or SOCKS5 proxy for the services you choose. On Linux, launch desktop apps, Firefox tabs and terminal tools. On Android, use the system HTTP proxy with compatible apps and Firefox, or connect Telegram to the local SOCKS5 proxy.

<p align="center">
  <img src="docs/dark.png" width="46%" alt="Apps tab on Arch Linux in dark mode">
  &nbsp;
  <img src="docs/light.png" width="46%" alt="Apps tab on Arch Linux in light mode">
</p>

Both screenshots show the **Apps** tab on Arch Linux. English and dark mode are the defaults. Open **Settings** to switch to Russian or the light theme. Your choices take effect immediately and stay on this device.

## Choose a platform

| Feature | Arch Linux | Android |
| --- | --- | --- |
| Proxy browsing | Your regular Firefox window | Firefox or the default browser |
| Installed apps | Launcher and supported client settings | Android system proxy and Telegram SOCKS5 |
| Missing apps | Official download pages | Google Play |
| Routes | Domain exclusions and HAPP rules | Domain exclusions and HAPP rules |
| Background operation | Tray and optional login startup | Foreground proxy service |
| Provision a VPS | SSH installer | Use an existing proxy |
| Terminal tools | Codex CLI and Claude Code in Fish | — |

## Install

### Arch Linux · x86-64

Download the package from [Releases](https://github.com/EnsixD/Relay/releases/latest). In the download directory, run

```sh
sudo pacman -U ./relay-ai-1.0.2-1-x86_64.pkg.tar.zst
```

Open **Relay** from your application menu or run `relay-ai`. Tested on **Arch Linux with Hyprland**. The package uses Electron 43, Python, GTK, dconf and Ayatana AppIndicator. Firefox and Fish are optional.

### Android · 9 and newer

Relay 1.1 uses native Kotlin and Compose. Install the signed APK and grant the system proxy permission from an authorized computer. Earlier builds require the original signing key to update in place. Save your proxy link before switching signing keys.

```sh
adb install -r Relay-Android.apk
adb shell pm grant ru.relay.app android.permission.WRITE_SECURE_SETTINGS
```

This optional permission allows changes to secure settings. Relay uses it for the Android HTTP proxy. Some manufacturers block the grant command. You can also install with `adb install -r -g Relay-Android.apk` to grant all requested runtime and development permissions. Without ADB, use the displayed loopback HTTP address in Wi-Fi settings or use Telegram’s SOCKS5 integration.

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

### Linux launch modes

- **Open** runs the selected app once with proxy settings. Fully quit an existing instance first, including its tray process.
- **Auto proxy** creates a user launcher or Fish command. Reopen the app from the menu or start a new Fish shell. Existing custom launchers and functions are preserved.
- **Web** opens new tabs in your regular Firefox session. Quit Firefox once before first use, then start it through Relay. Keep Firefox set to **Use system proxy settings**. On Arch, Relay gives the browser a private dconf proxy configuration without changing your desktop proxy or Firefox profile. **Terminal** supports Codex CLI and Claude Code. Closing the window leaves the proxy and tray running.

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

On Linux, open **Settings → Copy VPS link** after installing a proxy. The link contains your proxy password and the SHA-256 fingerprint of the server certificate. Keep it private. On Android, paste the complete line into **Add proxy → Check and save**. Relay verifies the server certificate against this fingerprint before sending credentials. Older links containing the full certificate are still accepted. HTTPS sites still use the Android system trust store.

Relay restricts the selected private SSH key to owner-only access if necessary. Select a regular file you own, without the .pub suffix. Verify the SSH fingerprint independently before deployment.

## Privacy and limitations

- No VPN interface, root-level network routing or system DNS changes. Clients and extensions can ignore proxy flags. UDP calls and some sign-in flows may require separate support.
- Only use trusted proxies. Ordinary HTTP and SOCKS5 do not encrypt the proxy connection. HTTPS site traffic still uses TLS.
- Linux stores credentials in private files under `~/.config/relay-ai` with mode 0600. Android encrypts saved credentials with Android Keystore. Do not share configuration files.
- Other processes on the same device can reach the loopback proxy. Android sites use the selected browser’s session.

## Build from source

Clone the repository and run the following commands at its root. The Arch packaging script archives the current Git commit.

```sh
git clone https://github.com/EnsixD/Relay.git
cd Relay
./packaging/build.sh
```

For Android, install JDK 21, Android SDK platform 36 and Build Tools 36. Set ANDROID_HOME and provide a signing key with alias relay. The application, Compose components and networking code live in separate app, design and network modules.

```sh
export RELAY_KEYSTORE=/absolute/path/to/your-keystore.p12
read -rs -p "Keystore password " RELAY_STORE_PASSWORD
export RELAY_STORE_PASSWORD
cd android
./gradlew :app:assembleRelease
unset RELAY_STORE_PASSWORD
```

The build produces `android/app/build/outputs/apk/release/app-release.apk`. A locally signed APK cannot update an installation signed by a different key.

### Check Android link compatibility

Run the standalone checks from the repository root with a JDK.

~~~sh
javac -d android/build/checks android/network/src/main/java/ru/relay/app/ProxyLink.java android/checks/LinkCheck.java
java -cp android/build/checks ru.relay.app.LinkCheck
~~~

## License and credits

Copyright © 2026 EnsixD. Relay is source-available under the [PolyForm Noncommercial License 1.0.0](LICENSE). Commercial use requires separate permission from the rights holder.

Third-party code and service marks remain subject to their own terms. See [icon sources](icons/SOURCES.md) and [third-party notices](NOTICE.md).
