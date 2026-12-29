<p align="center">
  <img src="docs/2-tanks/hero.jpg" alt="AquaTank: two ESP32s, two tanks, one app" width="100%">
</p>

<p align="center">
  <a href="https://github.com/Rakshan-kaveri/AquaTank/raw/main/apk/AquaTank-v2.1.apk"><img src="https://img.shields.io/badge/Download-APK-22d3ee?style=for-the-badge&logo=android&logoColor=white" alt="Download APK"></a>
  <img src="https://img.shields.io/badge/ESP32-×2-3b82f6?style=for-the-badge&logo=espressif&logoColor=white" alt="ESP32 x2">
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-a78bfa?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin Compose">
  <img src="https://img.shields.io/badge/License-MIT-34d399?style=for-the-badge" alt="MIT">
</p>

# AquaTank

**Automatic water-tank pump control for a 3-floor house, built from two ESP32s, an ultrasonic sensor and two hobby servos, plus an Android app.**

The tank is on the roof. The pump switch is on the ground floor. Someone used to run up and down the stairs to check the level and press the button.
AquaTank measures the water from the roof, decides on its own when to pump, and **physically presses the existing pump starter with servos**, so no mains wiring was touched.

- 📡 **Roof sensor node:** ESP32-DEVKIT-UE + two waterproof ultrasonic sensors, one per tank, each measuring every 100 ms.
- 🪣 **Second tank:** level, litres, in/out flow and alerts. Display only: nothing ever switches a pump because of it.
- 🌙 **No gaps at night:** when the ground board is switched off, the roof board remembers the last 12 hours and hands them over in the morning.
- 🔋 **Levels without the ground board:** it shares a power point with the pump, so it can be off. The app then reads both tanks straight from the roof board, even with the home WiFi off.
- 🌍 **From anywhere:** through Tailscale, or directly over the internet with a small server on any VM. No open port at home.
- 🧠 **Ground-floor controller:** ESP32 that decides, presses the ON/OFF buttons with two MG90S servos, and plays a tune.
- 📱 **AquaTank app:** Kotlin + Jetpack Compose, with a live animated tank, overflow guards, schedules, history and alarms.
- 🛡️ **Safety first:** nothing switches on a single reading. Every decision has a confirmation window, and the pump stops if anything looks wrong.

---

## 🔀 Pick your setup: 1 tank or 2 tanks

Both versions are kept in this repo. The ground-floor wiring and the pump rules are the same in both.

| | **1 tank** (original) | **2 tanks** (latest) |
|---|---|---|
| ESP32 code | [`firmware/1-tank`](firmware/1-tank) (ground 1.4) | [`firmware/2-tanks`](firmware/2-tanks) (2.1) |
| App | [`AquaTank-v1.2.apk`](apk/AquaTank-v1.2.apk) · [source](app-1-tank) | [`AquaTank-v2.1.apk`](apk/AquaTank-v2.1.apk) · [source](app) |
| Images | [`docs/1-tank`](docs/1-tank) | [`docs/2-tanks`](docs/2-tanks) |
| Sensors on the roof ESP32 | 1 (D5, D18) | 2 (D5, D18 and D19, D21) |
| Graph while the ground board is off | Gap | Filled in, up to 12 hours |
| Levels in the app while the ground board is off | No | Yes, live from the roof board |
| Use it from anywhere | Tailscale | Tailscale or your own server |

Use the same version on both ESP32s and the phone. The 2-tank version also works with only one sensor connected.

---

## 🗺️ System overview

### 1 tank

<p align="center"><img src="docs/1-tank/system-overview.png" alt="System overview with 1 tank" width="100%"></p>

### 2 tanks

<p align="center"><img src="docs/2-tanks/system-overview.png" alt="System overview with 2 tanks" width="100%"></p>

1. The **sensor node** pings the water surface 15 times, throws away outliers and sends the distance to the controller every 2 s. Tank 2 has its own sensor on the same board; the two take turns, so they never hear each other.
2. The **controller** decides. It starts the pump when the water drops to **110 cm** below the sensor (held for 30 s) and stops it at **40 cm** (held for 5 s).
3. A **servo presses the starter's ON or OFF button**: one servo at a time, 120° rest → 17° press → back, then it goes limp.
4. The **app** talks to the controller over home WiFi, Tailscale or the internet, and to the roof board when the controller is off. You can watch the level, start or stop the pump, and change every limit.

---

## 🧠 Pump logic (runs on the ESP32, not the phone)

<p align="center"><img src="docs/diagrams/pump-logic.png" alt="Pump logic" width="100%"></p>

| Rule | What happens |
|---|---|
| **Auto start** | Reading ≥ 110 cm for 30 s, auto mode on, no alarm, not quiet hours → press **ON** (rising tune) |
| **Auto stop** | Reading ≤ 40 cm (or water inside the sensor's blind zone) for 5 s → press **OFF** (falling tune) |
| **Sensor offline** | No reading for 60 s while pumping → stop + alarm |
| **Dry run / no supply** | Level rose < 2 cm in 20 min → stop + alarm |
| **Max run time** | 180 min → stop + alarm |
| **Manual start near full** | ≤ 50 cm → "nearly full" warning. ≤ 40 cm → "**will overflow**" confirmation, and the run is limited to 1–5 min |
| **Started by hand?** | Level climbs steadily for 10 min while the pump is marked OFF → tracked as ON, so it still stops at full |
| **Reboot** | Controller presses OFF once, since it can't know the starter's real state |
| **Schedules / quiet hours** | Up to 6 daily runs (skipped if nearly full). Quiet hours block *auto* start only |

All limits are editable from the app's **Settings → Pump controller** section.

---

## 🔌 Ground floor: pump controller wiring

<p align="center"><img src="docs/diagrams/ground-floor-wiring.png" alt="Ground-floor wiring" width="100%"></p>

| Part | Connects to |
|---|---|
| 12 V 0.5 A adapter | HW-131 breadboard supply DC jack (both outputs set to **5 V**) |
| HW-131 **OUT A** | Servo power rail with **1000 µF 25 V** + **0.1 µF** across it (stripe/short leg → GND) |
| HW-131 **OUT B** | ESP32 **VN** (= VIN, top-left pin next to GND) and **GND**, plus the buzzer |
| Servo **ON** signal | **D18** through 1 kΩ |
| Servo **OFF** signal | **D19** through 1 kΩ |
| Buzzer **SIG** (VCC, GND, SIG, NC) | **D27**. NC stays unconnected |

> 💡 The HW-131 uses linear AMS1117 regulators. If a stiff switch makes the ESP32 reset during a press, use an **LM2596 buck converter** (12 V → 5.5 V).

**Buzzer sounds:** passive buzzer → rising tune for pump ON, falling tune for OFF, siren for alarms. Active buzzer → long beep, two beeps, three quick beeps. Set `BUZZER_PASSIVE` in the firmware.

---

## 🌊 Roof: tank sensor node

### 1 tank

<p align="center"><img src="docs/1-tank/tank-sensor-wiring.png" alt="Tank sensor wiring" width="100%"></p>

| JSN-SR04T pin | ESP32-DEVKIT-UE |
|---|---|
| VCC | **VN** (5 V from USB) |
| GND | **GND** |
| TRIG | **D5** |
| ECHO | **D18** through a divider: ECHO → 1k → D18 → 1k → 1k → GND (5 V → 3.3 V) |

Mount the sensor pointing straight down, **at least 25 cm above the full line** (the sensor can't measure closer). Fit a wide stilling pipe under it to calm ripples. The echo is timed with an interrupt, so WiFi traffic can't skew the reading.

### 2 tanks: add a second sensor

<p align="center"><img src="docs/2-tanks/roof-wiring.png" alt="Roof wiring, both tank sensors" width="100%"></p>

| JSN-SR04T #2 | ESP32-DEVKIT-UE |
|---|---|
| VCC / GND | **VN** / **GND** (the VN next to GND at the USB end; the other pin marked VN is a signal pin) |
| TRIG | **D19** |
| ECHO | **D21** through its own 1k / 1k + 1k divider |

Then open **Settings → Tank 2** in the app, enter the diameter and depth, and use **Use reading** to fill in the sensor distances. Not connected? Tank 1 works exactly the same.

### 🌙 When the ground board is off (2-tank version)

The roof board averages both levels every 5 minutes and keeps the last **12 hours** (also in flash, so a power cut doesn't lose them). When the ground board comes back, it gets the missing points and slots them into the graph, where they appear on a grey background. Those old readings only fill the graph and never reach the pump logic. Whether the pump ran during that time can't be known.

> ⚠️ Stop the pump before switching the ground board off. With the board off, nothing can press OFF when the tank is full.

**This tank:** Ø 450 cm. The sensor reads 150 cm when empty and 40 cm when full, so 110 cm of water ≈ **17,495 L** at the full mark.

---

## 📱 The app

### 2 tanks (v2.1)

<p align="center">
  <img src="docs/2-tanks/screenshots/01-home.png" width="19%" alt="Home with both tanks">
  <img src="docs/2-tanks/screenshots/02-home-pump-on.png" width="19%" alt="Pump on, dark theme">
  <img src="docs/2-tanks/screenshots/03-tank2-graph.png" width="19%" alt="Tank 2 level graph">
  <img src="docs/2-tanks/screenshots/04-in-out.png" width="19%" alt="Water in and out">
  <img src="docs/2-tanks/screenshots/05-tank2-setup.png" width="19%" alt="Tank 2 setup">
</p>
<p align="center">
  <img src="docs/2-tanks/screenshots/06-ground-off.png" width="24%" alt="Ground controller off, levels live from the roof board">
  <img src="docs/2-tanks/screenshots/07-wifi-off.png" width="24%" alt="Home WiFi off, last reading and the roof hotspot button">
  <img src="docs/2-tanks/screenshots/08-internet.png" width="24%" alt="Internet access in Settings">
</p>

### 1 tank (v1.2)

<p align="center">
  <img src="docs/1-tank/screenshots/01-home-filling.png" width="24%" alt="Home, filling">
  <img src="docs/1-tank/screenshots/06-pump-on.png" width="24%" alt="Pump on">
  <img src="docs/1-tank/screenshots/07-home-light.png" width="24%" alt="Light theme">
  <img src="docs/1-tank/screenshots/02-nearly-full-warning.png" width="24%" alt="Nearly-full warning">
</p>
<p align="center">
  <img src="docs/1-tank/screenshots/03-timers.png" width="24%" alt="Timers">
  <img src="docs/1-tank/screenshots/04-history.png" width="24%" alt="History">
  <img src="docs/1-tank/screenshots/05-settings.png" width="24%" alt="Settings">
</p>

### What it does

- **Both tanks side by side:** level, litres, flow in L/h and when tank 2 will be low or full at the present rate.
- **Pump control always under your thumb:** a fixed bar at the bottom of Home with the power button and Auto / Manual.
- **Graphs for each tank:** level, plus litres in and out per hour or per day.
- **Alerts:** low water in either tank, tank 2 full (optional), alarms and sensor problems, also about every 15 minutes while the app is closed.
- **Live tanks** with two-layer waves, bubbles while filling and real sloshing physics: tilt the phone or tap the tank.
- **Big power button** with overflow guards (nearly-full warning, "will overflow" confirmation with a timed run).
- **Connection details:** tap the line under the title for WiFi, controller, sensor health and signal strength.
- **Timers:** quiet hours and pump schedules stored *on the controller*. Reminders are notifications on the phone.
- **Settings:** find the controller automatically on your WiFi, tank levels in cm, glitch protection, safety limits, servo angles and the buzzer.
- **Demo mode:** a simulated tank, so you can try everything without hardware.
- **Water level history:** the ground controller records both levels every 5 minutes for 7 days (saved to flash), plus every pump ON/OFF and who did it. The app's Graphs tab draws it over 24 h / 3 days / 7 days / 30 days, shades pump runs by source (App, Auto, Schedule, Hand start…), highlights water from another pipe, and totals litres from the pump vs the other pipe.
- **Other pipe vs hand start:** while the pump is OFF, rises up to a set level (default 93%) are treated as another water source; a rise past it means the pump was started by hand, so the controller tracks it and stops it at full.
- **Overflow guard:** if someone starts the pump by hand and the water passes the full mark while still rising, the controller presses OFF once (and raises an alarm if the level keeps climbing).
- **Use it from anywhere:** the app picks the best way in by itself: home WiFi, then [Tailscale](https://tailscale.com), then your own server on the internet. No port forwarding.

### 🔀 Which way the app takes

```mermaid
flowchart LR
  App["📱 AquaTank app"]
  Relay["☁️ Your server<br/>(server/ folder)"]
  Ground["🧠 Ground ESP32<br/>pump + both levels"]
  Roof["📡 Roof ESP32<br/>both levels, 24/7 power"]
  App -- "home WiFi or Tailscale" --> Ground
  App -- "ground board off" --> Roof
  App -- "home WiFi off: the roof board's own hotspot" --> Roof
  App -- "HTTPS" --> Relay
  Ground -. "calls out over HTTPS" .-> Relay
  Roof -. "calls out over HTTPS" .-> Relay
```

| Situation | What the app shows |
|---|---|
| Everything on | Levels, graphs and pump control |
| Ground board off (no power at the pump) | Live levels, litres, flow and graph from the roof board. Pump control is greyed out |
| Home WiFi off too, near the tanks | The same, after tapping **Connect** to join the roof board's own hotspot |
| Home WiFi off too, away from home | The last reading and how old it is (with the internet server) |

The roof board opens its password-protected hotspot one minute after the home WiFi disappears and closes it when the WiFi is back. Open the app **once at home while both boards are on**: it then learns the roof board's address and hotspot password by itself. On Android 9 and older, join the hotspot in the phone's WiFi settings.

### 🌐 Internet access with your own server

A small relay runs on any Debian/Ubuntu VM. Both ESP32s call out to it over HTTPS and wait for work, so the home router needs no open port and no public IP.

```bash
git clone https://github.com/Rakshan-kaveri/AquaTank.git
cd AquaTank/server
sudo bash install.sh
```

It prints a **pairing code**. On the home WiFi, paste it in the app under **Settings → Connection → Internet access**; the app hands both boards their keys. Options (own address, Cloudflare Tunnel, new key, removal) are in [`server/README.md`](server/README.md).

- The key that gives commands is only on your phone and your server. The ESP32s get a different one that can't give commands.
- A command is never stored. If the ESP32 can't take it right now it is refused, and one that arrives more than 15 s late is ignored (only a stop still counts).
- Auto-stop, overflow guard and run limits stay on the ESP32 and work without internet.
- WiFi details, keys and sensor readings can only be changed on the home network.

### 🌍 Remote access with Tailscale

The ESP32s can't run Tailscale, so an always-on device at home (PC, old phone or Raspberry Pi) shares the home network with your tailnet:

1. Install Tailscale on that home device and on your phone.
2. On the home device, turn on the **subnet router** for your home range, e.g. `tailscale set --advertise-routes=192.168.1.0/24`.
3. In the Tailscale admin console, approve that route (*Edit route settings*).
4. On the phone, keep **Use Tailscale subnets** on. Using an exit node too? Turn on **Allow local network access** so at home the app still talks to the controller directly.

An exit node on its own isn't enough: it only carries internet traffic, not traffic to devices on the home LAN. The app shows how it's connected (*Home WiFi* or *Remote · Tailscale*) and says exactly what's missing when it can't reach home.

**[⬇️ Download the APK](https://github.com/Rakshan-kaveri/AquaTank/raw/main/apk/AquaTank-v2.1.apk)** (Android 8.0+), or build it yourself in Android Studio.

---

## 🚀 Getting started

### 1. Firmware

Libraries (Arduino IDE → Library Manager): **ESP32Servo** (Kevin Harrington), **ArduinoJson v7** (Benoit Blanchon). Board: **ESP32 Dev Module**.

Prefer VS Code? The ground controller folder includes a `platformio.ini`, and so does the roof folder: open the folder with the PlatformIO extension and press **Upload** (it fetches both libraries itself).

For each sketch in `firmware/1-tank` or `firmware/2-tanks`:

```bash
cp secrets.example.h secrets.h   # then put your WiFi name/password in secrets.h
```

`secrets.h` is in `.gitignore`, so your WiFi password never ends up on GitHub.

1. Flash `pump_controller_ground` → ground-floor ESP32. The Serial Monitor (115200) prints its IP.
2. Flash `tank_sensor_3rd_floor` → 3rd-floor ESP32. It finds the controller by name (`tankpump`) or uses `SECRET_CONTROLLER_IP`.
3. Reserve both boards' IPs in your router (Static DHCP), for example `.200` and `.201`.
4. **First test with the pump's breaker OFF**: tap Start/Stop and tune the servo angles in the app.

### 2. App

Open the project in Android Studio → **Build → Build APK(s)**, or grab the ready-made APK from [`apk/AquaTank-v2.1.apk`](apk/AquaTank-v2.1.apk).
Want to build the 1-tank app instead? Its source is in `app-1-tank`: swap that folder in for `app` and build.
In the app: Settings → turn off **Demo mode** → **Find controller automatically**.

---

## 🧩 Controller API

| Method | Endpoint | Purpose |
|---|---|---|
| `GET` | `/api/status` | Both tanks (cm, %), pump, auto mode, alarm, sensor health |
| `POST` | `/api/pump/start` | `{"force":false}` → `200`, or `409 {"needConfirm":"near\|full\|nosensor"}` |
| `POST` | `/api/pump/stop` | Stop |
| `POST` | `/api/auto` | `{"enabled":true}` |
| `GET/POST` | `/api/settings` | Levels, safety limits, servo angles, quiet hours, schedules |
| `POST` | `/api/pump/assume` | Correct the pump state without pressing anything |
| `POST` | `/api/alarm/clear` | Clear an alarm |
| `GET` | `/api/log` | Controller event log |
| `GET` | `/api/history?since=t` | Both levels every 5 minutes for 7 days, plus pump ON/OFF |
| `POST` | `/api/sensor` | Used by the roof board every 2 s (both tanks) |
| `POST` | `/api/backfill` | Used by the roof board to hand over missed points |
| `GET/POST` | `/api/cloud` | Internet server address and key (home network only) |

The roof board answers `/api/hello`, `/api/status`, `/api/history` and `/api/cloud` in the same format, plus `/api/ap` for its hotspot (home network only).

---

## 📁 Project layout

```
firmware/
  1-tank/                    original ESP32 code, one sensor
  2-tanks/                   latest ESP32 code, two sensors + 12-hour memory
    pump_controller_ground/  ground ESP32: logic, servos, buzzer, REST API
    tank_sensor_3rd_floor/   roof ESP32: ultrasonic sensors → controller
server/                      relay for internet access (Python, one file) + installer
app/                         Android app 2.1, two tanks (Kotlin, Jetpack Compose, Material 3)
app-1-tank/                  source of app 1.2, one tank
docs/
  1-tank/                    diagrams and screenshots, one tank
  2-tanks/                   diagrams and screenshots, two tanks
  diagrams/                  ground-floor wiring and pump logic (same for both)
  WIRING.md                  detailed wiring notes
apk/                         ready-to-install Android APKs, v1.2 (1 tank) and v2.1
```

## ⚠️ Safety

This project presses a mains pump starter mechanically and never touches mains wiring. Keep it that way unless you're qualified.
Always test servo travel with the pump's breaker off, and keep the starter's own overload protection in place.

## License

MIT © Rakshan Kumar
