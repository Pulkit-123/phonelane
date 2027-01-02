# PhoneLane

Control which network channel and Private DNS each app or website uses.

Standard network routing behaves like a traffic cop who knows only one rule: send every car down the same road. When a single work app stalls on flaky Wi-Fi and needs a steadier connection, your normal option is flipping the entire laptop onto a mobile hotspot. That is a blunt instrument. Suddenly system updates, video calls, and cloud backups pile onto your limited phone data just to keep one critical service running.

PhoneLane splits that road by host name on laptops and by app on Android. Selected traffic rides mobile data or encrypted Private DNS (DoH or DoT), while regular downloads and browsing stay on Wi-Fi. When a laptop host recovers on Wi-Fi, the relay moves it back automatically.

- **Laptop:** a Python script (macOS or Windows, standard library only) with a control page in your browser.
- **Phone:** a small Android app (Android 10+) that relays the chosen connections over mobile data.
- **No server in between, no account.** The two talk directly to each other on your local network. Only a bug report you choose to send goes through a relay.

> Check your network's acceptable-use rules before using this. You are responsible for how you use it.

## How it works

```mermaid
flowchart LR
    subgraph LAPTOP["Laptop (macOS / Windows)"]
        APP["Claude Code / browser"]
        RELAY["PhoneLane relay<br/>127.0.0.1:8767"]
        APP --> RELAY
    end

    subgraph PHONE["Android phone"]
        PROXY["PhoneLane app<br/>TLS proxy :8765"]
    end

    ROUTER(("Wi-Fi<br/>network"))
    CHOSEN["Chosen sites<br/>e.g. api.anthropic.com"]
    OTHER["Everything else"]

    RELAY -- "chosen sites: TLS over local Wi-Fi" --> PROXY
    PROXY -- "mobile data" --> CHOSEN
    RELAY -- "other sites: direct" --> ROUTER
    ROUTER --> OTHER
```

1. PhoneLane points your apps at a small relay on your own laptop.
2. The relay looks at each connection's host name. A chosen host goes to the phone; anything else goes straight out over Wi-Fi.
3. The phone opens the connection to the site over **mobile data** and passes bytes back and forth.
4. HTTPS stays end to end between your app and the site. The phone sees host names and byte counts, not page contents (plain `http://` pages are not encrypted, so it could read those).

The laptop and phone must be able to reach each other: the same Wi-Fi, or the laptop on the phone's hotspot. Some networks isolate devices from each other; use the hotspot there.

### Pairing

```mermaid
sequenceDiagram
    participant L as Laptop
    participant P as Phone
    L->>L: Show QR code containing a random pairing key
    P->>L: Scan it, open the pairing page on the laptop (port 8766)
    P->>P: Open the app and confirm
    P->>L: Certificate fingerprint + HMAC signed with the key
    L->>L: Check the signature, remember the fingerprint
    L->>P: From now on: TLS to that exact certificate, with the key
```

The pairing key reaches the phone through the camera (it sits in the part of the link after `#`, which browsers do not send over the network).

### Which way does a connection go?

```mermaid
flowchart TD
    A["New connection"] --> B{"Host ticked<br/>on the control page?"}
    B -- "no" --> D["Direct over Wi-Fi"]
    B -- "yes" --> C{"Daily limit reached?"}
    C -- "yes" --> D
    C -- "no" --> E["Through the phone, on mobile data"]
```

To save mobile data, PhoneLane also checks whether a phone-routed site connects over Wi-Fi, and moves it back to Wi-Fi by itself when it does.

## Install

New here? The [quick start guide (PDF)](docs/PhoneLane-Quick-Start.pdf) shows each step with pictures.

You need:

- A laptop with Python installed: **3.9 or newer** on macOS, **3.10 or newer** on Windows 10/11.
- An **Android phone**, Android 10 or newer, with mobile data on. (An iPhone cannot run the app, but an iPhone user can borrow a friend's Android phone.)

### 1. Get the laptop part

Download `PhoneLane-Mac.zip` or `PhoneLane-Windows.zip` from [Releases](../../releases/latest) and unzip it. It already contains the Android app. If you already have the app, its **Laptop** tab shows this address and has a **Send link to my laptop** button.

### 2. Start it

- **macOS:** right-click `PhoneLane.command` and choose **Open**. If macOS still will not open it, go to *System Settings > Privacy & Security* and click **Open Anyway**.
- **Windows:** right-click the zip, choose **Extract All**, then double-click `PhoneLane.bat`. If Windows warns, click **More info > Run anyway**, and allow it on private networks when the firewall asks.

Leave the terminal window open. A control page opens in your browser.

### 3. Pair the phone

1. On the control page, open **Pairing QR & controls**.
2. Scan the code with the phone's camera.
3. First time only: tap **1. Download PhoneLane** and install it (allow installs from your browser). Then scan the code again.
4. Tap **2. Open PhoneLane** and confirm.
5. Tap **Start** in the app. The laptop page should show **Connected**.

## Installed from F-Droid?

- You have the phone app. **Mobile-data fallback** and **Private DNS** (Apps tab) work on their own, with no laptop.
- For a laptop, download the laptop part (step 1 above) and pair (step 3). Skip **Download PhoneLane**: you already have the app.
- F-Droid updates the app. F-Droid and GitHub builds are signed with different keys, so switching between them means uninstalling first.
- What the app stores, sends and asks permission for: [PRIVACY.md](PRIVACY.md).

## Daily use

1. Start PhoneLane on the laptop and tap **Start** in the phone app.
2. Press **Start** on the control page if it is not on already. Tick **Send browser traffic through PhoneLane too** for websites.
3. When you finish, press **Quit**. PhoneLane puts your settings back.

### What you can do on the control page

| Feature | What it does |
|---|---|
| Site list | Claude hosts are ticked from the start. Paste any address to add it. Untick to send it over Wi-Fi again. |
| Private DNS per site | Works with no phone paired. Save providers in **DNS providers** (Cloudflare, Google and Quad9 are built in), pick one per site row, and run **Test** to check if the site connects over this network. |
| Suggested sites | With browser routing on, sites that keep failing to connect are listed **unticked**, so they use no mobile data until you approve them. |
| Grouping | Related hosts (`poki.com`, `poki-cdn.com`) share one tick, total and limit. |
| Data limits | A daily total and a per-site limit, in MB. Claude hosts are exempt unless you give them their own limit. |
| Network health & inspector | Check whether plain DNS, DoT (`:853`), DoH, and TLS work on this network, and inspect recent routing decisions with one-tap **Use phone**. |
| Shareable presets | Export or import saved providers and site rules as JSON (no pairing keys or device details). |
| Logs | Sites that did not connect, and what PhoneLane did. |

### Phone app screens

The Android app has three tabs in the bottom bar:

- **Laptop:** relay status with **Start**/**Stop**, **Mobile data** (today's usage, **Route laptop sites over mobile data** switch, and a daily limit for laptops that aren't yours, once one is paired), and **Paired laptops**.
- **Apps:** per-app **Private DNS** (pick a saved provider per app, or leave it on the network's DNS) and **Mobile-data fallback** over a local VPN, with **All** / **On** filters, search, provider-name badges, and a detail sheet for each app showing its monthly mobile and Wi-Fi usage. When Android's own Private DNS is set to a hostname, PhoneLane warns you on **Start** so you can switch it to Automatic. You can also toggle phone routing from the **Phone routing** Quick Settings tile, and PhoneLane recovers routing after a reboot or notifies you if another VPN takes over.
- **Settings:** **DNS providers** (Cloudflare, Google and Quad9 are built in; add `https://...` DNS-over-HTTPS or hostname DNS-over-TLS providers, run **Test** per row, remove added ones with **Undo**), **Phone routing usage** (monthly totals, optional monthly mobile data limit in MB, and **How phone routing works & privacy**), **Appearance** (Auto, Light, Sepia, Dark), **About PhoneLane**, **Report a bug**, and **Quit PhoneLane**. About is its own screen: version, **Check for updates**, **Source code**, **Licence**, **Privacy policy**, **Donate** and **Contact**.

### Sharing one phone

One phone can serve up to **3 laptops**. A friend runs PhoneLane on their laptop, and the phone owner scans their QR code. Friends get a daily limit (500 MB by default) that the owner can change, and **Remove** cuts a laptop off at once. **This spends the phone owner's mobile data.**

## Battery use

The app holds mobile data only while it needs it:

- The mobile network is requested when a connection opens and released 30 seconds after the last one closes.
- Connections with no data for 5 minutes are closed; apps simply reconnect.
- After 10 minutes with nothing open and no traffic, PhoneLane switches itself off. Tap **Start** to resume.
- The laptop checks on the phone every 30 seconds while data moves and every 2 minutes when quiet.

The first request after a quiet spell can take a moment longer.

Relaying while Claude is busy cost roughly 4 to 5 percent battery an hour in one measurement on one phone. Keeping the phone plugged in, using 4G instead of 5G (usually draws less, unmeasured), shorter chats, and tapping **Stop** when unused help.

## Reporting a bug

Use **Report a bug** (app: **Settings**; laptop page: its own card). You see exactly what the report contains, with addresses, links and emails removed. Then choose:

- **Send report:** it goes through a Cloudflare relay ([source](relay/README.md)) into the developer's private GitHub repository. No account needed.
- **Open GitHub issue:** opens a [new issue](https://github.com/Pulkit-123/phonelane/issues) filled in with that text. Issues are public, need a GitHub account, and the text reaches GitHub when the page opens. A very long report is cut short there.
- **Copy report:** to share it any other way.

See [PRIVACY.md](PRIVACY.md).

## Updating

Both the laptop control page (under **Pairing QR & controls**) and the Android app (**Settings** tab) have a **Check for updates** button. Updates are only checked when you click it.

- **From 1.0:** install 1.1 by hand once, because 1.0 did not have the update button.
- **Android signing key:** Starting with **1.4.0**, release APKs are signed with a dedicated release key (earlier builds used a debug key). Upgrading from 1.3.2 or earlier requires uninstalling once first. Android only accepts updates signed with the same key, so a locally built APK cannot update a release APK without uninstalling first.

## Install on Android from Uptodown

[Get PhoneLane on Uptodown](https://phonelane.en.uptodown.com/android). This is the phone app only. For a laptop, also download the laptop part (step 1 above) and pair (step 3), skipping **Download PhoneLane**.

## Install on Android via Obtainium

Add `https://github.com/Pulkit-123/phonelane` in [Obtainium](https://obtainium.imranr.dev/) to install and receive updates straight from GitHub Releases.

## What it changes on your laptop

All of it is undone by **Stop** or **Quit**.

- Sets `HTTPS_PROXY` in `~/.claude/settings.json` (`%USERPROFILE%\.claude\settings.json`) to the local relay.
- With browser routing on, sets the system's automatic proxy (PAC) address.
- Keeps its own state in `~/.config/phonelane` (macOS) or `%APPDATA%\PhoneLane` (Windows).

A small watchdog process restores these if the script is killed. After a power cut, start PhoneLane once and press **Quit**.

## Security

- Laptop to phone uses TLS, pinned to the certificate seen at pairing. Proxy requests need the pairing key.
- The phone relays only ports 80 and 443 and refuses private and loopback addresses.
- The control page answers only on the laptop itself.
- The pairing page and the APK download are served over plain HTTP on your local network. On a network you do not trust, pair over the phone's hotspot, or install the APK from Releases.
- The relay on `127.0.0.1:8767` has no password, so other programs on your laptop can use it while PhoneLane is on.
- This is a personal project and has not had an independent security audit.

## Phone routing limits

- Android allows only one active VPN at a time, so PhoneLane's phone routing cannot run alongside another VPN app.
- Private DNS supports DNS-over-HTTPS (`https://...`, port 443) and DNS-over-TLS (bare hostname, port 853). If the chosen provider cannot be reached over either Wi-Fi or mobile data, lookups fail with `SERVFAIL` (never silently falling back to plain DNS). If Android's own Private DNS is set to a hostname, per-app choices may not apply.
- When apps in the tunnel do not all share the same DNS choice, PhoneLane sets answer TTLs to 0 so Android does not reuse one app's cached answer for another.
- IPv6 is not routed by the local VPN.
- For apps with mobile-data fallback on, PhoneLane makes test TLS connections (no app data) to sites those apps open, over Wi-Fi and, if that fails, over mobile data.
- A substitute page sent with a valid HTTPS certificate cannot be told apart from the real site, so mobile-data fallback does not start for it.
- While the code is open and the design stays narrow, PhoneLane has not had an independent security audit.

## Troubleshooting

| Problem | Fix |
|---|---|
| `502 Cellular network unavailable` | Turn mobile data on. |
| Phone not reachable | Same network? If it isolates devices, use the phone's hotspot. Is the app started? |
| Claude Code says "Couldn't connect through your proxy (ERR_PROXY_TUNNEL)" | On a Mac, PhoneLane also shows a notification. Open the PhoneLane page. If it says the phone is not reachable, check that the app is started and both are on the same network. |
| Claude stopped after a break | The phone switched itself off. Tap **Start**. |
| Port already in use | Close whatever uses `8766` or `8767`, or set `PHONELANE_PORT` / `PHONELANE_RELAY_PORT`. |

## Build from source

No Gradle and no third-party libraries. You need a JDK (17 or newer) and the Android SDK with `platforms/android-36` and build-tools 36.x. The build scripts run on macOS or Linux.

```bash
bash test.sh     # Python tests, Java tests, then builds the APK
bash build.sh    # just the APK: build/phonelane.apk
bash package.sh  # release zips in build/dist
```

Then run `python3 mac/phonelane.py` (it works on Windows too, despite the folder name).

`build.sh` creates its own signing key on first run. An APK you build cannot install over the released one; uninstall the old app first.

| Path | Contents |
|---|---|
| `android/src/.../core/` | Proxy logic in plain Java, testable without a phone |
| `android/src/.../` | The app: screen, background service, mobile network |
| `mac/` | Laptop script, control page, relay |

## Status

Version 1.4.0: adds per-site and per-app Private DNS (DoH and DoT), live connection inspector, network health check, shareable JSON presets, domain rule overrides, network profiles, and upstream HTTP/SOCKS5 proxy channels (laptop).

## Support

[Donate through GitHub Sponsors](https://github.com/sponsors/Pulkit-123).

## Licence

[MIT](LICENSE). The PKA Studios name and logo are not covered by the MIT licence and may not be reused without permission (see [NOTICE](NOTICE)). Not affiliated with Anthropic.
