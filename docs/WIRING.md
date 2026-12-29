# AquaTank wiring

Two ESP32 boards on the same home Wi-Fi:

| Board | Where | Firmware | Job |
|---|---|---|---|
| ESP32 (30-pin) | Ground floor, at the pump starter | `firmware/2-tanks/pump_controller_ground` | Brain: auto/manual logic, presses the starter buttons with 2 servos, buzzer, app API |
| ESP32-DEVKIT-UE + antenna | 3rd floor, on the tank | `firmware/2-tanks/tank_sensor_3rd_floor` | Measures the water in both tanks, sends it to the ground board every 2 s, remembers 12 h, shows the levels by itself when the ground board is off |

Only one tank? The original code is in `firmware/1-tank`, or use the 2-tank code and leave the second sensor off.

The sensor board finds the ground board by name (`tankpump`), so no IP typing is needed between them.
The app finds the ground board with **Settings → Find controller automatically**.

Arduino libraries: **ESP32Servo** (Kevin Harrington) and **ArduinoJson** v7 (Benoit Blanchon). Board: **ESP32 Dev Module**.

---

## Ground floor (pump controller)

### Power — 12 V 0.5 A adapter

A servo pushing a stiff switch can briefly pull close to 1 A at 5 V. The 12 V 0.5 A adapter is OK for that **only through a buck converter**, which turns the extra volts into extra current. The breadboard supply (HW-131) wastes them as heat and can't do it reliably.

Buy one **LM2596 buck converter module** (or MP1584 / XL4015) and set it up:

1. Connect the adapter: barrel jack + → buck **IN+**, − → **IN−**.
2. **Before connecting anything else**, put a multimeter on **OUT+ / OUT−** and turn the brass screw until it reads **5.5 V**.
3. Then wire the outputs:

```
12V adapter ──► Buck IN+ / IN-
                 Buck OUT+ (5.5 V) ──┬── ESP32 VN pin (top-left, next to GND = VIN)
                                     ├── Servo ON  red wire
                                     ├── Servo OFF red wire
                                     ├── Buzzer VCC
                                     ├──(+) 2200 µF 16 V capacitor (-)──┐
                                     └──(+) 100 µF capacitor near ESP32 (-)┐
                 Buck OUT- (GND) ────┴── ESP32 GND, both servo brown wires, buzzer GND, capacitor (-) legs
```

### Capacitors

* **2200 µF, 16 V or higher** electrolytic (1000 µF is the minimum) across the servo + and −, placed right where the servo wires join.
  It supplies the current spike when a servo starts pushing, so the ESP32 doesn't reset.
* **100 µF** across the ESP32's VN and GND (optional, helps if WiFi drops when a servo moves).
* **Polarity matters**: the leg next to the stripe on the can is **−** and goes to GND. Backwards = it can pop.

### Signals

| From | To ESP32 |
|---|---|
| Servo **ON** orange (signal) | **D18** |
| Servo **OFF** orange (signal) | **D19** |
| Buzzer SIG (module) | **D27** |
| On-board LED | GPIO 2 (solid = pump on, blinking = alarm) |

Only one servo ever moves at a time; the firmware powers a servo only for its press and lets it go limp afterwards.
Servos rest at **120°** and press at **17°**. Tune both from the app (Settings → Servos) without reflashing.

### Buzzer

Connect a buzzer module (VCC, GND, SIG/I/O, and NC on some modules): VCC → 5.5 V rail, GND → GND, SIG → **D27**, NC → nothing.

To find out which kind you have, power it and touch SIG to VCC for a second:

* **Just a click → passive buzzer.** This is the firmware default (`BUZZER_PASSIVE = true`).
  Pump ON = rising tune, pump OFF = falling tune, alarm = siren every 15 s, short chirp at power-up.
* **Continuous beep → active buzzer.** Set `BUZZER_PASSIVE = false`.
  Pump ON = one long beep, pump OFF = two short beeps, alarm = three quick beeps every 15 s.
  If it sounds all the time and goes quiet when it should beep, also set `BUZZER_ACTIVE_LOW = true`.
* **Bare 2-pin 5 V active buzzer** (no module): don't drive it straight from the pin. Use an NPN transistor (BC547 or 2N2222):

```
D27 ──[1 kΩ]── base
               emitter ── GND
               collector ── buzzer (−)
buzzer (+) ── 5.5 V rail
```

### Uploading code

Unplug the wire to **VN** before plugging in USB-C, so the laptop and the buck converter never feed the board together. Keep GND connected.

### If you don't have a buck converter yet

You can test with the HW-131 breadboard supply set to 5 V, **with the 2200 µF capacitor on its 5 V rail**, but expect the supply to get hot and the ESP32 to reset if the switch is very stiff.
If it resets during a press, the controller reboots and presses OFF for safety, so the pump won't start: that's the sign you need the buck converter.

---

## 3rd floor (tank sensor)

```
5 V phone charger ──► ESP32-DEVKIT-UE USB-C
ESP32 VN (5 V out when on USB) ── Sensor VCC
ESP32 GND ─────────────────────── Sensor GND
ESP32 D5  ─────────────────────── Sensor TRIG
Sensor ECHO ──[1k]──┬── ESP32 D18
                    [1k]
                    [1k]
                    └── GND            (three 1k resistors = 3.3 V at D18)
```

### Tank 2 sensor (same board)

![Tank 2 wiring](2-tanks/tank-2-sensor-wiring.png)

```
Sensor 2 VCC  ── ESP32 VN          Sensor 2 GND ── ESP32 GND
Sensor 2 TRIG ── ESP32 D19
Sensor 2 ECHO ──[1k]──┬── ESP32 D21
                      [1k]
                      [1k]
                      └── GND       (its own three 1k resistors, at the ESP32 end)
```

* The board has **two pins marked VN**. 5 V is the one next to GND at the USB end. The other, between D34 and VP, is a signal pin.
* Put the sensor's green board in a small waterproof box beside tank 2 and run the **4 wires** (about 5 m) to the ESP32. Don't lengthen the probe's own cable.
* Cat5/Cat6 works well. Twist TRIG with a GND wire and ECHO with a GND wire, and use the spare pair for 5 V / GND.
* If its readings jump about, add 100 µF across VCC and GND at the sensor board (stripe to GND).

### Mounting

* Mount the sensor pointing straight down, at least **25 cm above the full water line** (it can't measure closer).
  Your numbers: empty tank = **150 cm**, full = **40 cm**, auto start = **110 cm**.
* Keep the beam away from the tank walls and the inlet pipe. A wide stilling pipe (10 cm or more) under the sensor stops ripples.
* Check the reading against a tape once; if it's off by a percentage, set `CAL_SCALE` in the sensor firmware (actual ÷ shown).

---

## First start

1. Flash the **ground** board, open Serial Monitor (115200): note `Controller address: http://192.168.x.x`.
2. Flash the **sensor** board: it should print `Found controller at ...` and `-> ok` every 2 s.
3. In the app: Settings → turn off Demo mode → **Find controller automatically**.
4. With the pump's mains supply **switched off at the breaker**, tap Start / Stop and watch the servos press the buttons. Adjust the angles in Settings → Servos.
5. Switch the mains back on, run one fill while watching, and note the cm/min the app shows. Set Safety → "Stop if level rises less than … within …" to match.
6. Reserve both boards' IP addresses in your router (Static DHCP), e.g. `.200` for the ground board and `.201` for the sensor.
