# PhoneLane privacy

PhoneLane has no account, no server of its own, no ads and no analytics. The developer receives nothing.

**Stored on your phone only:** your settings, the laptops you paired (name and pairing key), data usage counts per app and per laptop, and the apps you switched on. Android backup is turned off for the app.

**What leaves your phone**

- Traffic you route goes to the sites your apps and laptop ask for, over mobile data or Wi-Fi.
- Private DNS: for the apps you choose, DNS lookups go to the provider you entered. Its privacy policy applies. Nothing is preset.
- Mobile-data fallback: for apps with it on, PhoneLane makes test TLS connections, with no app data, to sites those apps open.
- Check for updates: only when you tap it, the app asks GitHub for the latest release. The button is hidden when F-Droid installed the app.

**What PhoneLane can see:** host names, addresses and byte counts. It cannot read HTTPS contents. Plain `http://` traffic is not encrypted, so it passes through PhoneLane readable.

**Local network:** the laptop connects to the phone over TLS. The pairing page is served by the laptop over plain HTTP on your network.

**Permissions**

| Permission | Why |
|---|---|
| Network access and network state | Relay connections and hold the mobile network |
| VPN (asked when you start app routing) | A local VPN on the phone to route the apps you choose. No remote VPN server |
| Foreground service, wake lock | Keep relaying with the screen off |
| Notifications | Show that PhoneLane is running or was interrupted |
| Run at startup | Resume app routing after a restart |

The app lists your launchable apps so you can choose which to route. The list stays on the phone.

Questions: open an issue at https://github.com/Pulkit-123/phonelane/issues
