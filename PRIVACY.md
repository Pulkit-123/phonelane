# PhoneLane privacy

PhoneLane has no account, no ads and no analytics. Nothing reaches the developer unless you send a bug report yourself.

**Stored on your phone only:** your settings, the laptops you paired (name and pairing key), data usage counts per app and per laptop, and the apps you switched on. Android backup is turned off for the app.

**What leaves your phone**

- Traffic you route goes to the sites your apps and laptop ask for, over mobile data or Wi-Fi.
- Private DNS: for the apps or sites you choose (phone app or laptop part), DNS lookups go to the provider you picked. That provider learns the names you look up with it, and its privacy policy applies. On the phone nothing is preset; on the laptop Cloudflare, Google and Quad9 are listed for you to pick, and nothing is used until you choose one and start Private DNS.
- Mobile-data fallback: for apps with it on, PhoneLane makes test TLS connections, with no app data, to sites those apps open.
- Check for updates: only when you tap it, the app asks GitHub for the latest release. The button is hidden when F-Droid installed the app.

**Bug reports** (only when you choose **Report a bug**)

You see the whole report before it goes anywhere. It holds: what you typed, a random report number with the date and time, the PhoneLane version, the system version (and on Android the phone's make and model), which features are on, how many laptops and apps are set up, and the last error. Links, addresses, emails, host names, long codes and phone numbers are removed from the text. It cannot recognise people's names, so check your note. No site names, app list, laptop names, history or screenshots are included.

Nothing is sent until you choose how:

- **Send report:** the text you see goes through a relay on Cloudflare into the developer's private GitHub repository, which also opens an issue there with your note. Like any server, the relay sees your IP address.
- **Open GitHub issue:** the text is put into the address of GitHub's new-issue page, so GitHub receives it as soon as the page opens (and your browser may keep it in its history). If you submit the issue it is public and carries your GitHub name. A very long report is cut short there.
- **Copy report:** it goes to your clipboard; what happens next is up to you.

The **Donate** and other links in **About** only open a web page in your browser. PhoneLane handles no payments.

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
