<p align="center">
  <img src="docs/diagrams/hero.jpg" alt="AquaTank: two ESP32s, one rooftop tank, zero overflows" width="100%">
</p>

<p align="center">
  <a href="https://github.com/Rakshan-kaveri/AquaTank/raw/main/apk/AquaTank-v1.1.apk"><img src="https://img.shields.io/badge/Download-APK-22d3ee?style=for-the-badge&logo=android&logoColor=white" alt="Download APK"></a>
  <img src="https://img.shields.io/badge/ESP32-×2-3b82f6?style=for-the-badge&logo=espressif&logoColor=white" alt="ESP32 x2">
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-a78bfa?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin Compose">
  <img src="https://img.shields.io/badge/License-MIT-34d399?style=for-the-badge" alt="MIT">
</p>

# AquaTank

**Automatic water-tank pump control for a 3-floor house, built from two ESP32s, an ultrasonic sensor and two hobby servos, plus an Android app.**

The tank is on the roof. The pump switch is on the ground floor. Someone used to run up and down the stairs to check the level and press the button.
AquaTank measures the water from the roof, decides on its own when to pump, and **physically presses the existing pump starter with servos**, so no mains wiring was touched.

- 📡 **3rd-floor sensor node:** ESP32-DEVKIT-UE + waterproof ultrasonic sensor, measuring the water every 100 ms.
- 🧠 **Ground-floor controller:** ESP32 that decides, presses the ON/OFF buttons with two MG90S servos, and plays a tune.
- 📱 **AquaTank app:** Kotlin + Jetpack Compose, with a live animated tank, overflow guards, schedules, history and alarms.
- 🛡️ **Safety first:** nothing switches on a single reading. Every decision has a confirmation window, and the pump stops if anything looks wrong.

---

## 🗺️ System overview

<p align="center"><img src="docs/diagrams/system-overview.png" alt="System overview" width="100%"></p>

1. The **sensor node** pings the water surface 15 times, throws away outliers and sends the distance to the controller every 2 s.
2. The **controller** decides. It starts the pump when the water drops to **110 cm** below the sensor (held for 30 s) and stops it at **40 cm** (held for 5 s).
3. A **servo presses the starter's ON or OFF button**: one servo at a time, 120° rest → 17° press → back, then it goes limp.
4. The **app** talks to the controller over home WiFi. You can watch the level, start or stop the pump, and change every limit.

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

## 🌊 3rd floor: tank sensor node

<p align="center"><img src="docs/diagrams/tank-sensor-wiring.png" alt="Tank sensor wiring" width="100%"></p>

| JSN-SR04T pin | ESP32-DEVKIT-UE |
|---|---|
| VCC | **VN** (5 V from USB) |
| GND | **GND** |
| TRIG | **D5** |
| ECHO | **D18** through a divider: ECHO → 1k → D18 → 1k → 1k → GND (5 V → 3.3 V) |

Mount the sensor pointing straight down, **at least 25 cm above the full line** (the sensor can't measure closer). Fit a wide stilling pipe under it to calm ripples. The echo is timed with an interrupt, so WiFi traffic can't skew the reading.

**This tank:** Ø 450 cm. The sensor reads 150 cm when empty and 40 cm when full, so 110 cm of water ≈ **17,495 L** at the full mark.

---

## 📱 The app

<p align="center">
  <img src="docs/screenshots/01-home-filling.png" width="24%" alt="Home, filling">
  <img src="docs/screenshots/02-nearly-full-warning.png" width="24%" alt="Nearly-full warning">
  <img src="docs/screenshots/03-timers.png" width="24%" alt="Timers">
  <img src="docs/screenshots/04-history.png" width="24%" alt="History">
</p>
<p align="center">
  <img src="docs/screenshots/06-pump-on.png" width="24%" alt="Pump on">
  <img src="docs/screenshots/07-home-light.png" width="24%" alt="Light theme">
  <img src="docs/screenshots/05-settings.png" width="24%" alt="Settings">
</p>

- **Live tank** with two-layer waves, bubbles while filling and real sloshing physics: tilt the phone or tap the tank.
- **Big power button** with overflow guards (nearly-full warning, "will overflow" confirmation with a timed run).
- **Status chips** for WiFi, controller, sensor health and signal strength, plus a banner when the sensor misbehaves.
- **Timers:** quiet hours and pump schedules stored *on the controller*. Reminders are notifications on the phone.
- **History:** live level chart, the controller's own log and app events.
- **Settings:** find the controller automatically on your WiFi, tank levels in cm, glitch protection, safety limits, servo angles and the buzzer.
- **Demo mode:** a simulated tank, so you can try everything without hardware.
- **Overflow guard:** if someone starts the pump by hand and the water passes the full mark while still rising, the controller presses OFF once (and raises an alarm if the level keeps climbing).
- **Use it from anywhere:** on the home WiFi it talks to the controller directly; away from home it goes through [Tailscale](https://tailscale.com) automatically. No port forwarding, nothing on the ESP32s changes.

### 🌍 Remote access with Tailscale

The ESP32s can't run Tailscale, so an always-on device at home (PC, old phone or Raspberry Pi) shares the home network with your tailnet:

1. Install Tailscale on that home device and on your phone.
2. On the home device, turn on the **subnet router** for your home range, e.g. `tailscale set --advertise-routes=192.168.1.0/24`.
3. In the Tailscale admin console, approve that route (*Edit route settings*).
4. On the phone, keep **Use Tailscale subnets** on. Using an exit node too? Turn on **Allow local network access** so at home the app still talks to the controller directly.

An exit node on its own isn't enough: it only carries internet traffic, not traffic to devices on the home LAN. The app shows how it's connected (*Home WiFi* or *Remote · Tailscale*) and says exactly what's missing when it can't reach home.

**[⬇️ Download the APK](https://github.com/Rakshan-kaveri/AquaTank/raw/main/apk/AquaTank-v1.1.apk)** (Android 8.0+), or build it yourself in Android Studio.

---

## 📸 The real build

<p align="center">
  <img src="docs/photos/01-ground-controller-breadboard.jpg" width="49%" alt="Ground controller on a breadboard">
  <img src="docs/photos/02-esp32-wiring-top.jpg" width="49%" alt="ESP32 wiring, top view">
</p>
<p align="center">
  <img src="docs/photos/03-power-board-capacitors.jpg" width="32%" alt="Power board and capacitors">
  <img src="docs/photos/05-power-board-hw131.jpg" width="32%" alt="HW-131 power board">
  <img src="docs/photos/06-esp32-devkit-pinout.jpg" width="32%" alt="ESP32 DevKit pinout">
</p>

---

## 🚀 Getting started

### 1. Firmware

Libraries (Arduino IDE → Library Manager): **ESP32Servo** (Kevin Harrington), **ArduinoJson v7** (Benoit Blanchon). Board: **ESP32 Dev Module**.

Prefer VS Code? The ground controller folder includes a `platformio.ini`: open `firmware/pump_controller_ground` with the PlatformIO extension and press **Upload** (it fetches both libraries itself).

For each sketch in `firmware/`:

```bash
cp secrets.example.h secrets.h   # then put your WiFi name/password in secrets.h
```

`secrets.h` is in `.gitignore`, so your WiFi password never ends up on GitHub.

1. Flash `firmware/pump_controller_ground` → ground-floor ESP32. The Serial Monitor (115200) prints its IP.
2. Flash `firmware/tank_sensor_3rd_floor` → 3rd-floor ESP32. It finds the controller by name (`tankpump`) or uses `SECRET_CONTROLLER_IP`.
3. Reserve both boards' IPs in your router (Static DHCP), for example `.200` and `.201`.
4. **First test with the pump's breaker OFF**: tap Start/Stop and tune the servo angles in the app.

### 2. App

Open the project in Android Studio → **Build → Build APK(s)**, or grab the ready-made APK from [`apk/AquaTank-v1.1.apk`](apk/AquaTank-v1.1.apk).
In the app: Settings → turn off **Demo mode** → **Find controller automatically**.

---

## 🧩 Controller API

| Method | Endpoint | Purpose |
|---|---|---|
| `GET` | `/api/status` | Level (cm, %), pump, auto mode, alarm, sensor health |
| `POST` | `/api/pump/start` | `{"force":false}` → `200`, or `409 {"needConfirm":"near\|full\|nosensor"}` |
| `POST` | `/api/pump/stop` | Stop |
| `POST` | `/api/auto` | `{"enabled":true}` |
| `GET/POST` | `/api/settings` | Levels, safety limits, servo angles, quiet hours, schedules |
| `POST` | `/api/pump/assume` | Correct the pump state without pressing anything |
| `POST` | `/api/alarm/clear` | Clear an alarm |
| `GET` | `/api/log` | Controller event log |
| `POST` | `/api/sensor` | Used by the sensor node |

---

## 📁 Project layout

```
firmware/
  pump_controller_ground/    ground ESP32: logic, servos, buzzer, REST API
  tank_sensor_3rd_floor/     3rd-floor ESP32: ultrasonic measurement → controller
app/                         Android app (Kotlin, Jetpack Compose, Material 3)
docs/
  diagrams/                  system, logic and wiring diagrams (PNG + SVG)
  screenshots/               app screenshots
  photos/                    the real build
  WIRING.md                  detailed wiring notes
apk/                         ready-to-install Android APK
```

## ⚠️ Safety

This project presses a mains pump starter mechanically and never touches mains wiring. Keep it that way unless you're qualified.
Always test servo travel with the pump's breaker off, and keep the starter's own overload protection in place.

## License

MIT © Rakshan Kumar
