# CS536 Bonus Project: Smart-Glasses Live Streaming + Lens-style AI Search

Live video from INMO Air 2 smart glasses is streamed to an Android phone, which relays it to a laptop browser, and on demand via glasses/phone sends the current frame to the Claude vision API and shows the answer on the glasses.

> **Network note (recent update).** The code at tags `BONUS-PartA`, `BONUS-PartB`, `BONUS-PartC`, `BONUS-PartD` assumed the **Android phone itself was the Wi-Fi hotspot**: the glasses found the phone by reading their Wi-Fi gateway address (with a hard-coded fallback IP) and used TCP port 5000. The current version no longer depends on that. The glasses now **discover the phone automatically** by probing their local subnet, so **any working hotspot or Wi-Fi network works**: an iPhone hotspot, another Android phone's hotspot, or a router, as long as the glasses, the Android phone (and optionally the laptop) are on the same network and the network allows device-to-device traffic. The default port is now **5757**. Checking out an older tag still needs the Android phone to host the hotspot.

## Repository layout

```
PhoneReceiver/      Android Studio project for the phone (receiver, relay, Claude search, logger)
GlassesStream/      Android Studio project for the glasses (camera sender, result display)
pull_logs.sh      pulls the run CSVs from the phone over adb
analyze.py        turns the CSVs into figures and summary tables
README.md
```

## Requirements

- INMO Air 2 glasses with developer mode / USB debugging enabled (see INMO's docs)
- An Android phone (developer options + USB debugging on)
- A network the glasses, phone, and (optionally) laptop can all join: a phone hotspot or a router. The hotspot's host needs internet for the Claude API call.
- Laptop with Android Studio, `adb` (Android platform-tools), and Python 3 with `pandas` and `matplotlib` for Part C
- A Claude API key from console.anthropic.com (separate from a claude.ai subscription; a few dollars of credit is plenty)

## Setup

### 1. Add your API key (phone project only)

In `PhoneReceiver/local.properties`

```
ANTHROPIC_API_KEY=sk-ant-your-key-here
```

`PhoneReceiver/app/build.gradle.kts` reads it into `BuildConfig.ANTHROPIC_API_KEY`. After editing, sync Gradle and rebuild.

### 2. Permissions

- Phone manifest: `INTERNET`, `ACCESS_NETWORK_STATE`, and `android:usesCleartextTraffic="true"` on `<application>`.
- Glasses manifest: `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CAMERA`.

### 3. Install the apps

In Android Studio, open each project, pick its device in the device dropdown, and press Run:

1. `PhoneReceiver` → the Android phone
2. `GlassesStream` → the glasses

## Running

1. **Start a network.** Turn on a hotspot (or use a router) and join the **glasses** and the **Android phone** to it. If the Android phone is itself the hotspot host, the glasses just join it. Make sure the phone has internet.
2. **Open the phone app first.** It shows `Waiting for glasses...` and a line like `Laptop: http://<phone-ip>:8080/`.
3. **Open the glasses app.**
   It starts streaming automatically and finds the phone on its own; the status line reads `Connected to <ip>`, then `Streaming ~15 fps`. The first connection can take a couple of seconds while it scans the subnet.
4. **Search (Part B).** Point the glasses at something and trigger a search: tap the phone's **Search** button, tap the glasses touchpad, or click the left side of the glasses. The glasses show "Searching...", then a yellow title and a few lines of text, typically in 1 to 3 seconds.

## Part C: recording performance traces

All metrics are logged by the phone app, so no root or packet capture is needed.

1. In the phone app, type a **scenario name** (for example `lab_5g`, `home_pal`, `campus_iphonehotspot`). Runs are grouped by this name, so use the same name for the same condition.
2. Tap **START logging**, use the glasses for 1 to 5 minutes (including several searches), then tap **STOP logging**. Each run is saved as `<scenario>_runNN.csv`, and the run number increments automatically. A live panel shows fps, uplink, downlink, jitter, stalls, RTT, tap-to-result, and API time while you work.
3. Pull the CSVs to the laptop:
   ```
   ./pull_logs.sh <phone-serial> raw_logs
   ```