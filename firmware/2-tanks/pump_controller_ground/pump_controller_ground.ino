/*
  TANK PUMP SYSTEM — GROUND-FLOOR CONTROLLER (ESP32, regular 30-pin board)

  Job of this board
    - Receives water-distance readings from the 3rd-floor sensor ESP32 over WiFi
    - Decides when the pump runs (auto mode, manual commands from the app)
    - Presses the existing pump starter buttons with two MG90S servos
      (servo ON presses the green/start button, servo OFF presses the red/stop button)
    - Serves the REST API that the Android app talks to
    - Shows a second tank too (level only: nothing here ever switches a pump because of tank 2)
    - Takes the readings the roof board remembered while this board was switched off
    - Optional: can be reached from anywhere through your own small server (Tailscale and home WiFi still work)

  Setup: copy secrets.example.h to secrets.h in this folder and put your WiFi name/password in it.

  Libraries (Arduino IDE -> Tools -> Manage Libraries)
    - ESP32Servo   by Kevin Harrington
    - ArduinoJson  by Benoit Blanchon (version 7)

  Board: "ESP32 Dev Module"

  Wiring
    Servo ON  signal -> GPIO 18        Servo OFF signal -> GPIO 19
    Servo red wires  -> 5-6V servo supply (NOT the ESP32 pins, see wiring guide)
    Servo brown wires-> GND (shared with ESP32 GND)
    Buzzer module (VCC, GND, SIG, NC): VCC -> 5.5V, GND -> GND, SIG -> GPIO 27, NC -> nothing
                     Set BUZZER_PASSIVE below to match your buzzer:
                       passive (clicks on plain power): pump ON = rising tune, pump OFF = falling tune, alarm = siren
                       active  (beeps on plain power):  pump ON = one long beep, pump OFF = two short beeps, alarm = 3 quick beeps
    Status LED: on-board LED (GPIO 2)

  Safety rules built in
    - Only one servo is ever powered/moving at a time (press queue, servo detached after each press)
    - Auto start only after the "start" distance has held for N seconds (sensor glitches ignored)
    - Auto stop at the "stop" distance (full)
    - Pump stopped if: the sensor goes silent, max run time reached, or the level does not rise
    - Manual start near/at full needs confirmation in the app; forced runs are time-limited
*/

#include <WiFi.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <LittleFS.h>
#include <ArduinoJson.h>
#include <ESP32Servo.h>
#include <time.h>
#include <sys/time.h>
#include <initializer_list>
#include <atomic>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>

// ======================= WIFI =======================
// Your WiFi name/password live in secrets.h (not in git). Copy secrets.example.h -> secrets.h and fill it in.
#include "secrets.h"
const char *WIFI_SSID = SECRET_WIFI_SSID;
const char *WIFI_PASS = SECRET_WIFI_PASS;
const char *HOSTNAME  = "tankpump";        // the sensor board finds this board by this name
// Tip: reserve a fixed IP for this board in your router (Static DHCP / address reservation),
// e.g. 192.168.1.200, and put the same address in the sensor board's secrets.h.
const char *FW_VERSION = "2.1.0";
const char *CLOUD_NAME = "ground";

// ======================= PINS =======================
const int SERVO_ON_PIN  = 18;   // same pins as your old AquaTank firmware
const int SERVO_OFF_PIN = 19;
const int BUZZER_PIN    = 27;
const int LED_PIN       = 2;
// true  = passive buzzer: just CLICKS when SIG is held at VCC -> plays real tunes
// false = active buzzer: BEEPS by itself when SIG is held at VCC -> fixed-pitch beep patterns
const bool BUZZER_PASSIVE = true;
const bool BUZZER_ACTIVE_LOW = false;  // active buzzers only: true if it sounds when SIG is LOW

// Declared before any function so Arduino's auto-generated prototypes can see them
enum SvAction { SV_PRESS_ON, SV_PRESS_OFF, SV_REST_ON, SV_REST_OFF, SV_TEST_OFF };
enum SvPhase  { PH_IDLE, PH_SETTLE, PH_PRESS, PH_RETURN, PH_GAP };
struct Note { uint16_t freq; uint16_t ms; };   // buzzer note, freq 0 = silence
enum PendingSound { SND_NONE, SND_ON, SND_OFF, SND_TICK };

// distMm / dist2Mm: tank 1 / tank 2, 0 = no reading
// flags: bit 0 = pump ran, bit 1 = this board was off (pump state unknown), bits 4-7 = who started it
struct __attribute__((packed)) HistPoint { uint32_t t; uint16_t distMm; uint8_t flags; uint16_t dist2Mm; };
struct __attribute__((packed)) HistPointV1 { uint32_t t; uint16_t distMm; uint8_t flags; };   // firmware 1.4

struct Sched { uint16_t minute; uint16_t durMin; bool en; };
const int MAX_SCHED = 6;

// Tank 2 is display only. Kept apart from the pump settings so nothing about tank 1 changes.
struct Tank2Settings {
  uint8_t ver;
  bool    enabled;       // false until it is set up in the app
  uint8_t lowPct;        // "running low" at or below this
  uint8_t spare;
  float   emptyCm;       // sensor -> bottom of the tank
  float   fullCm;        // sensor -> water when full
  float   diaCm;         // inside diameter
};

struct Settings {
  // distances measured by the sensor, in cm from the sensor face
  float emptyCm;        // sensor -> bottom of empty tank
  float fullCm;         // full tank reading
  float startCm;        // auto start when the reading is at or beyond this
  float stopCm;         // auto stop when the reading is at or below this
  float nearCm;         // "nearly full" warning band above fullCm
  uint16_t startConfirmS;  // start condition must hold this long
  uint16_t stopConfirmS;   // stop condition must hold this long
  bool  autoEnabled;
  // safety
  uint16_t maxRunMin;      // hard limit for one run
  uint16_t noRiseMin;      // level must rise by noRiseCm within this time
  float    noRiseCm;
  uint16_t sensorTimeoutS; // stop if no good reading for this long while running
  uint16_t overrideMaxMin; // longest forced run allowed from the app
  // quiet hours (no AUTO start), minutes after midnight
  bool  quietEnabled;
  uint16_t quietStart;
  uint16_t quietEnd;
  // servos
  uint8_t restAngle;
  uint8_t pressOnAngle;
  uint8_t pressOffAngle;
  uint16_t pressHoldMs;
  bool  buzzerEnabled;
  // daily pump schedules (skipped if the tank is nearly full)
  uint8_t schedCount;
  Sched sched[MAX_SCHED];
};

Settings S;

void defaultSettings() {
  S.emptyCm = 150;  S.fullCm = 40;  S.startCm = 110;  S.stopCm = 40;  S.nearCm = 10;
  S.startConfirmS = 30;  S.stopConfirmS = 5;  S.autoEnabled = true;
  S.maxRunMin = 180;  S.noRiseMin = 20;  S.noRiseCm = 2;  S.sensorTimeoutS = 60;  S.overrideMaxMin = 5;
  S.quietEnabled = false;  S.quietStart = 22 * 60;  S.quietEnd = 6 * 60;
  S.restAngle = 120;  S.pressOnAngle = 17;  S.pressOffAngle = 17;  S.pressHoldMs = 800;
  S.buzzerEnabled = true;
  S.schedCount = 0;
  memset(S.sched, 0, sizeof(S.sched));
}

Preferences prefs;
WebServer server(80);
Servo servo;

// ======================= LOG =======================
struct LogEntry { time_t t; uint32_t up; char msg[72]; };
const int LOG_SIZE = 40;
LogEntry logBuf[LOG_SIZE];
int logHead = 0, logCount = 0;

void addLog(const char *fmt, ...) {
  LogEntry &e = logBuf[logHead];
  va_list ap; va_start(ap, fmt);
  vsnprintf(e.msg, sizeof(e.msg), fmt, ap);
  va_end(ap);
  time_t now; time(&now);
  e.t = (now > 1700000000) ? now : 0;
  e.up = millis() / 1000;
  logHead = (logHead + 1) % LOG_SIZE;
  if (logCount < LOG_SIZE) logCount++;
  Serial.printf("[log] %s\n", e.msg);
}

// ======================= SENSOR DATA =======================
float  sensDist = -1;
String sensState = "none";      // ok / close / noecho / unstable / none
float  sensSpread = 0;
int    sensGood = 0;
int    sensRssi = 0;
unsigned long sensLastMs = 0;   // last packet of any kind
unsigned long sensLastOkMs = 0; // last packet with a usable reading
float  lastOkDist = -1;         // distance from that packet (later "unstable" packets don't overwrite it)
bool   everHeardSensor = false;

bool sensorFresh() { return everHeardSensor && millis() - sensLastMs < (unsigned long)S.sensorTimeoutS * 1000UL; }

// The last good reading if it is recent enough, else NAN. Unlike readingUsable() this survives a few
// "unstable" packets in a row, which are normal while water is pouring in and the surface is choppy.
float recentOkDist(unsigned long maxAgeMs) {
  if (!everHeardSensor || lastOkDist < 0 || millis() - sensLastOkMs > maxAgeMs) return NAN;
  if (lastOkDist < S.fullCm - 15 || lastOkDist > S.emptyCm + 25) return NAN;
  return lastOkDist;
}

// a reading we trust enough to act on
bool readingUsable() {
  if (!sensorFresh() || sensState != "ok") return false;
  // anything far outside the tank's possible range is a glitch
  if (sensDist < S.fullCm - 15 || sensDist > S.emptyCm + 25) return false;
  return true;
}

// "close" from the sensor means water inside the blind zone = above the full mark
bool readingSaysOverFull() { return sensorFresh() && sensState == "close"; }

float levelPercent() {
  if (sensDist < 0) return -1;
  float p = 100.0 * (S.emptyCm - sensDist) / (S.emptyCm - S.fullCm);
  return constrain(p, 0, 100);
}

// Settings added in 1.4.0. Kept under their own key so the saved settings above stay valid.
struct Settings2 {
  uint8_t ver;
  bool    handDetect;         // notice a pump started by hand (only above otherPipeMaxPct)
  uint8_t otherPipeMaxPct;    // the other pipe fills up to about this much; a rise past it = hand start
  uint8_t spare;
};
Settings2 S2;
void defaultSettings2() { S2.ver = 1; S2.handDetect = true; S2.otherPipeMaxPct = 93; S2.spare = 0; }

float pctOf(float dist) {
  float p = 100.0 * (S.emptyCm - dist) / (S.emptyCm - S.fullCm);
  return constrain(p, 0, 100);
}

// ======================= TANK 2 (display only) =======================
Tank2Settings TK2;
void defaultTank2() { TK2.ver = 1; TK2.enabled = false; TK2.lowPct = 25; TK2.spare = 0; TK2.emptyCm = 150; TK2.fullCm = 30; TK2.diaCm = 150; }

const unsigned long T2_FRESH_MS = 60000UL;
const int   T2_MINUTES = 16;               // one reading a minute, used for the in/out flow rate
const float T2_REARM_PCT = 5;              // must climb this far above "low" before it can be low again
float  t2Dist = -1, t2Spread = 0;
String t2State = "none";
int    t2Good = 0;
bool   t2Heard = false;                    // the roof board reports a tank 2 at all (firmware 2.0+)
unsigned long t2LastMs = 0, t2LastOkMs = 0;
float  t2OkDist = -1;
float  t2Min[T2_MINUTES];
int    t2MinCount = 0;
unsigned long t2LastMinuteMs = 0, t2LowSinceMs = 0;
bool   t2Low = false;

bool t2Online() { return t2Heard && millis() - t2LastMs < T2_FRESH_MS; }
bool t2Close()  { return t2Online() && t2State == "close"; }
bool t2Usable() { return t2Online() && t2State == "ok" && t2Dist > 0 && t2Dist <= TK2.emptyCm + 25; }

float t2Pct(float dist) {
  float p = 100.0f * (TK2.emptyCm - dist) / (TK2.emptyCm - TK2.fullCm);
  return constrain(p, 0.0f, 100.0f);
}
// -1 = unknown
float t2Level() { return t2Close() ? 100.0f : (t2Usable() ? t2Pct(t2Dist) : -1.0f); }
float t2CapacityL() { return 3.14159265f * TK2.diaCm * TK2.diaCm / 4.0f * (TK2.emptyCm - TK2.fullCm) / 1000.0f; }

float median3(float a, float b, float c) { return max(min(a, b), min(max(a, b), c)); }

// How fast the level moves, in cm per hour (+ = filling). NAN until there are 10 good minutes.
float t2RateCmH() {
  float v[T2_MINUTES]; int at[T2_MINUTES]; int n = 0;
  for (int i = 0; i < t2MinCount; i++) if (!isnan(t2Min[i])) { v[n] = t2Min[i]; at[n] = i; n++; }
  if (n < 10) return NAN;
  float then = median3(v[0], v[1], v[2]), now = median3(v[n - 3], v[n - 2], v[n - 1]);
  int minutes = at[n - 2] - at[1];
  return minutes > 0 ? (then - now) / minutes * 60.0f : NAN;
}

void t2Tick() {
  unsigned long now = millis();
  if (now - t2LastMinuteMs >= 60000UL) {
    t2LastMinuteMs = now;
    if (t2MinCount == T2_MINUTES) { memmove(t2Min, t2Min + 1, sizeof(float) * (T2_MINUTES - 1)); t2MinCount--; }
    t2Min[t2MinCount++] = (t2OkDist > 0 && now - t2LastOkMs < 45000UL) ? t2OkDist : NAN;
  }
  float p = TK2.enabled ? t2Level() : -1;
  if (p < 0) { t2LowSinceMs = 0; if (!TK2.enabled) t2Low = false; return; }   // no reading: keep the last verdict
  if (p <= TK2.lowPct) {
    if (t2LowSinceMs == 0) t2LowSinceMs = now ? now : 1;
    if (!t2Low && now - t2LowSinceMs >= 60000UL) { t2Low = true; addLog("Tank 2 is low: %.0f%%", p); }
  } else {
    t2LowSinceMs = 0;
    if (t2Low && p >= TK2.lowPct + T2_REARM_PCT) { t2Low = false; addLog("Tank 2 back up to %.0f%%", p); }
  }
}

// ======================= LEVEL HISTORY =======================
// One point every 5 minutes for 7 days, plus every pump ON/OFF with who did it.
// Kept in RAM (about 19 KB) and saved to flash every 10 minutes and after every pump ON/OFF.
// Points missed while this board was off are filled in by the roof board (see handleBackfill).
const uint32_t HIST_STEP_S = 300;
const int HIST_MAX = 2016;                       // 7 days x 288 points a day
const int EVT_MAX = 300;
enum Src : uint8_t {                             // who started / stopped the pump
  SRC_NONE = 0, SRC_APP = 1, SRC_AUTO = 2, SRC_SCHEDULE = 3, SRC_FORCED = 4, SRC_HAND = 5,
  SRC_MARKED = 6, SRC_FULL = 7, SRC_SAFETY = 8, SRC_GUARD = 9, SRC_STARTUP = 10
};
const uint8_t FLAG_PUMP = 1, FLAG_WAS_OFF = 2;
struct __attribute__((packed)) PumpEvent { uint32_t t; uint8_t on; uint8_t src; };
HistPoint hist[HIST_MAX];
int histHead = 0, histCount = 0;
PumpEvent evts[EVT_MAX];
int evtHead = 0, evtCount = 0;
uint8_t runSrc = SRC_NONE;                       // who started the current run
bool histFsOk = false;
bool histDirty = false;
bool histSaveSoon = false;                       // pump just switched: don't wait for the timer
time_t   filledAt = 0;                           // last time the roof board filled in missed points
uint32_t bootId = 0;                             // new after every restart; tells the roof board to resend

uint8_t srcOf(const String &reason) {
  if (reason.startsWith("manual, forced")) return SRC_FORCED;
  if (reason.startsWith("manual")) return SRC_APP;
  if (reason.startsWith("auto")) return SRC_AUTO;
  if (reason.startsWith("schedule")) return SRC_SCHEDULE;
  if (reason.startsWith("forced")) return SRC_FORCED;
  if (reason.startsWith("detected")) return SRC_HAND;
  if (reason.startsWith("set from app")) return SRC_MARKED;
  if (reason.startsWith("tank full")) return SRC_FULL;
  if (reason.startsWith("overflow guard")) return SRC_GUARD;
  if (reason.startsWith("startup")) return SRC_STARTUP;
  return SRC_SAFETY;                             // sensor offline, max run time, level not rising
}

bool clockValid() { return time(nullptr) > 1700000000; }

void addEvent(bool on, uint8_t src) {
  if (!clockValid()) return;
  evts[evtHead] = { (uint32_t)time(nullptr), (uint8_t)(on ? 1 : 0), src };
  evtHead = (evtHead + 1) % EVT_MAX;
  if (evtCount < EVT_MAX) evtCount++;
  histDirty = true;
  histSaveSoon = true;
}

// ======================= PUMP STATE =======================
bool pumpOn = false;                 // what we believe the starter is doing
unsigned long pumpSinceMs = 0;
String pumpReason = "";
unsigned long overrideUntilMs = 0;   // forced run end (0 = no forced run)
unsigned long scheduleUntilMs = 0;   // scheduled run end (0 = not a scheduled run)
int lastFiredDay[MAX_SCHED];         // day-of-year each schedule last fired
String alarmMsg = "";
time_t alarmTime = 0;

unsigned long startCondSinceMs = 0;
unsigned long stopCondSinceMs = 0;
float noRiseRefDist = -1;
float runStartDist = -1;            // reading when the current run began (for rise rate)
unsigned long noRiseRefMs = 0;

// hand-start detection while we think the pump is off:
// one sample per minute from the last good reading. A minute without a good reading is a gap (NAN),
// not a reason to throw the history away. A steady climb of HAND_RISE_CM within HAND_WIN minutes
// means someone started the pump by hand.
const int   HAND_WIN = 8;
const float HAND_RISE_CM = 2.5f;
float minuteDist[HAND_WIN + 1];
int   minuteCount = 0;
unsigned long lastMinuteMs = 0;
float handRise = 0;

// overflow guard while we think the pump is off: water above the full mark (39 cm and closer) and
// still rising -> press OFF once. Re-armed only after the level is back below full.
const int   GUARD_WIN = 12;              // one sample every 20 s -> last 4 minutes
const float GUARD_RISE_CM = 1.5f;        // the level must be this much higher than 4 minutes ago
float guardDist[GUARD_WIN];
int   guardCount = 0;
unsigned long lastGuardMs = 0;
bool  guardFired = false;
unsigned long guardFiredMs = 0;
unsigned long guardOverSinceMs = 0;
unsigned long lastOffPressMs = 0;        // when we last pressed OFF ourselves
bool  guardFromFullStop = false;         // guardFired was set by our own "tank full" stop
bool  otherPipeLogged = false;           // logged "rising with pump OFF" for the current rise

bool overrideActive() { return overrideUntilMs != 0 && (long)(overrideUntilMs - millis()) > 0; }

// ======================= SERVO QUEUE (one servo at a time) =======================
const int QMAX = 6;
SvAction q[QMAX];
int qHead = 0, qLen = 0;
SvPhase phase = PH_IDLE;
SvAction current;
unsigned long phaseUntil = 0;
int attachedPin = -1;

bool queued(SvAction a) {
  if (phase != PH_IDLE && current == a) return true;
  for (int i = 0; i < qLen; i++) if (q[(qHead + i) % QMAX] == a) return true;
  return false;
}

bool enqueue(SvAction a) {
  if (queued(a) || qLen >= QMAX) return false;
  q[(qHead + qLen) % QMAX] = a;
  qLen++;
  return true;
}

bool servoBusy() { return phase != PH_IDLE || qLen > 0; }

// ---- buzzer: plays a list of notes without blocking ----
// freq 0 = silence. A passive buzzer plays each frequency; an active buzzer just sounds for any note > 0.

const Note MEL_ON[]    = {{523,130},{0,20},{659,130},{0,20},{784,130},{0,20},{1047,320}};   // C E G C' rising: "tank on"
const Note MEL_OFF[]   = {{1047,130},{0,20},{784,130},{0,20},{659,130},{0,20},{523,320}};   // falling: "tank off"
const Note MEL_ALARM[] = {{988,220},{740,220},{988,220},{740,220},{988,220},{740,220}};      // siren
const Note MEL_TICK[]  = {{2093,40}};
const Note MEL_BOOT[]  = {{784,90},{0,40},{1047,120}};

const Note BEEP_ON[]    = {{1,700}};                                   // one long beep
const Note BEEP_OFF[]   = {{1,150},{0,150},{1,150}};                    // two short beeps
const Note BEEP_ALARM[] = {{1,90},{0,90},{1,90},{0,90},{1,90}};         // three quick beeps
const Note BEEP_TICK[]  = {{1,40}};
const Note BEEP_BOOT[]  = {{1,60}};

const Note *melody = nullptr;
int melodyLen = 0, melodyIdx = 0;
unsigned long noteUntil = 0;

void buzzerWrite(bool on) { digitalWrite(BUZZER_PIN, (on != BUZZER_ACTIVE_LOW) ? HIGH : LOW); }

void buzzerNote(uint16_t freq) {
  if (BUZZER_PASSIVE) {
    if (freq > 0) tone(BUZZER_PIN, freq);
    else noTone(BUZZER_PIN);
  } else {
    buzzerWrite(freq > 0);
  }
}

void buzzerSilence() {
  if (BUZZER_PASSIVE) { noTone(BUZZER_PIN); digitalWrite(BUZZER_PIN, LOW); }
  else buzzerWrite(false);
}

void playNotes(const Note *notes, int count) {
  if (!S.buzzerEnabled) return;
  melody = notes; melodyLen = count; melodyIdx = 0;
  buzzerNote(melody[0].freq);
  noteUntil = millis() + melody[0].ms;
}

void serviceBuzzer() {
  if (melody == nullptr || (long)(millis() - noteUntil) < 0) return;
  melodyIdx++;
  if (melodyIdx >= melodyLen) { buzzerSilence(); melody = nullptr; return; }
  buzzerNote(melody[melodyIdx].freq);
  noteUntil = millis() + melody[melodyIdx].ms;
}

#define PLAY(m) playNotes(m, sizeof(m) / sizeof(m[0]))
void soundPumpOn()  { if (BUZZER_PASSIVE) PLAY(MEL_ON);    else PLAY(BEEP_ON); }
void soundPumpOff() { if (BUZZER_PASSIVE) PLAY(MEL_OFF);   else PLAY(BEEP_OFF); }
void soundAlarm()   { if (BUZZER_PASSIVE) PLAY(MEL_ALARM); else PLAY(BEEP_ALARM); }
void soundTick()    { if (BUZZER_PASSIVE) PLAY(MEL_TICK);  else PLAY(BEEP_TICK); }
void soundBoot()    { if (BUZZER_PASSIVE) PLAY(MEL_BOOT);  else PLAY(BEEP_BOOT); }

// Sounds are played after the servo has let go, so the tone never shares the PWM hardware with a moving servo.
PendingSound pendingSound = SND_NONE;
void playPending() {
  switch (pendingSound) {
    case SND_ON: soundPumpOn(); break;
    case SND_OFF: soundPumpOff(); break;
    case SND_TICK: soundTick(); break;
    default: break;
  }
  pendingSound = SND_NONE;
}

void attachServo(int pin) {
  servo.setPeriodHertz(50);
  servo.attach(pin, 500, 2400);
  attachedPin = pin;
}

void detachServo() {
  if (attachedPin >= 0) { servo.detach(); attachedPin = -1; }
}

void serviceServo() {
  unsigned long now = millis();
  if (phase != PH_IDLE && (long)(now - phaseUntil) < 0) return;

  switch (phase) {
    case PH_IDLE: {
      if (qLen == 0) return;
      if (melody != nullptr) return;            // let the buzzer finish first (servo and tone share PWM hardware)
      current = q[qHead]; qHead = (qHead + 1) % QMAX; qLen--;
      bool onServo = (current == SV_PRESS_ON || current == SV_REST_ON);
      attachServo(onServo ? SERVO_ON_PIN : SERVO_OFF_PIN);
      servo.write(S.restAngle);                 // start from rest so it doesn't jump
      phase = PH_SETTLE; phaseUntil = now + 350;
      break;
    }
    case PH_SETTLE: {
      if (current == SV_REST_ON || current == SV_REST_OFF) {   // just parking
        phase = PH_RETURN; phaseUntil = now + 300;
        break;
      }
      servo.write(current == SV_PRESS_ON ? S.pressOnAngle : S.pressOffAngle);
      phase = PH_PRESS; phaseUntil = now + S.pressHoldMs;
      break;
    }
    case PH_PRESS: {
      servo.write(S.restAngle);
      if (current == SV_PRESS_ON) {
        pumpOn = true; pumpSinceMs = now;
        noRiseRefDist = readingUsable() ? sensDist : -1; noRiseRefMs = now;
        runStartDist = noRiseRefDist;
        stopCondSinceMs = 0;
        addLog("Pump ON (%s)", pumpReason.c_str());
        pendingSound = SND_ON;
        minuteCount = 0; guardCount = 0;
        runSrc = srcOf(pumpReason);
        addEvent(true, runSrc);
      } else {
        if (pumpOn) addLog("Pump OFF (%s), ran %lu min", pumpReason.c_str(), (now - pumpSinceMs) / 60000UL);
        else addLog("OFF button pressed (%s)", pumpReason.c_str());
        if (pumpOn || pumpReason == "overflow guard") addEvent(false, srcOf(pumpReason));
        runSrc = SRC_NONE;
        pendingSound = (pumpReason == "startup safety") ? SND_TICK : SND_OFF;
        pumpOn = false; overrideUntilMs = 0; scheduleUntilMs = 0; startCondSinceMs = 0;
        minuteCount = 0; guardCount = 0; guardOverSinceMs = 0; lastOffPressMs = now;
        // our own "tank full" stop counts as the one OFF press for this fill: if the level still
        // climbs after it, the overflow guard raises an alarm instead of pressing again
        if (pumpReason == "tank full") { guardFired = true; guardFiredMs = now; guardFromFullStop = true; }
      }
      phase = PH_RETURN; phaseUntil = now + 600;
      break;
    }
    case PH_RETURN: {
      detachServo();                            // unpowered servo draws ~nothing
      playPending();                            // ON/OFF tune now that the servo has let go
      phase = PH_GAP; phaseUntil = now + 500;   // let the supply recover before the next move
      break;
    }
    case PH_GAP:
      phase = PH_IDLE;
      break;
  }
}

void requestStart(const String &reason) {
  pumpReason = reason;
  enqueue(SV_PRESS_ON);
}

void requestStop(const String &reason) {
  pumpReason = reason;
  enqueue(SV_PRESS_OFF);
}

void raiseAlarm(const String &msg) {
  if (alarmMsg != msg) addLog("ALARM: %s", msg.c_str());
  alarmMsg = msg;
  time(&alarmTime);
}

// ======================= TIME / QUIET HOURS =======================
bool timeValid() { time_t n; time(&n); return n > 1700000000; }

bool inQuietHours() {
  if (!S.quietEnabled || !timeValid()) return false;
  time_t n; time(&n);
  struct tm t; localtime_r(&n, &t);
  int m = t.tm_hour * 60 + t.tm_min;
  if (S.quietStart == S.quietEnd) return false;
  if (S.quietStart < S.quietEnd) return m >= S.quietStart && m < S.quietEnd;
  return m >= S.quietStart || m < S.quietEnd;   // crosses midnight
}

// ======================= SCHEDULES =======================
void runSchedules() {
  if (!timeValid()) return;
  time_t n; time(&n);
  struct tm t; localtime_r(&n, &t);
  int minute = t.tm_hour * 60 + t.tm_min;

  for (int i = 0; i < S.schedCount; i++) {
    Sched &sc = S.sched[i];
    if (!sc.en || sc.minute != minute || lastFiredDay[i] == t.tm_yday) continue;
    lastFiredDay[i] = t.tm_yday;
    char hhmm[8]; snprintf(hhmm, sizeof(hhmm), "%02d:%02d", sc.minute / 60, sc.minute % 60);

    if (pumpOn) { addLog("Schedule %s skipped - pump already running", hhmm); continue; }
    if (alarmMsg.length()) { addLog("Schedule %s skipped - alarm active", hhmm); continue; }
    if (readingSaysOverFull() || !readingUsable()) { addLog("Schedule %s skipped - no good sensor reading", hhmm); continue; }
    if (sensDist <= S.fullCm + S.nearCm) { addLog("Schedule %s skipped - tank nearly full", hhmm); continue; }

    scheduleUntilMs = millis() + (unsigned long)sc.durMin * 60000UL;
    if (scheduleUntilMs == 0) scheduleUntilMs = 1;
    requestStart(String("schedule ") + hhmm + ", " + sc.durMin + " min");
  }
}

// ======================= AUTO LOGIC =======================
String pendingText = "";

float median5(const float *v) {
  float a[5];
  for (int i = 0; i < 5; i++) a[i] = v[i];
  for (int i = 1; i < 5; i++) for (int j = i; j > 0 && a[j - 1] > a[j]; j--) { float t = a[j]; a[j] = a[j - 1]; a[j - 1] = t; }
  return a[2];
}

// A steady climb in the per-minute history: at least 4 good samples, the newest one good, no step down
// of more than 0.5 cm, no jump of more than 15 cm in a minute, and HAND_RISE_CM higher overall.
bool handStartSeen() {
  if (minuteCount < 4) return false;
  float last = minuteDist[minuteCount - 1];
  if (isnan(last)) return false;
  int good = 0;
  float first = NAN, prev = NAN;
  for (int i = 0; i < minuteCount; i++) {
    float v = minuteDist[i];
    if (isnan(v)) continue;
    if (!isnan(prev)) {
      float step = prev - v;                     // positive = water rose
      if (step < -0.5f || step > 15.0f) return false;
    }
    if (isnan(first)) first = v;
    prev = v;
    good++;
  }
  handRise = first - last;
  return good >= 4 && handRise > 0;
}

// Pump believed OFF but the water is above the full mark and still climbing: someone is filling the
// tank. Press OFF once (pressing OFF on a stopped pump does nothing). Never runs during our own run,
// which has its own full stop, and only looks above the full mark, so auto start/stop are untouched.
// Returns true if it pressed OFF.
bool overflowGuard(unsigned long now) {
  if (now - lastGuardMs >= 20000UL) {            // one sample every 20 s, last 4 minutes
    lastGuardMs = now;
    float g = recentOkDist(30000UL);
    if (!isnan(g)) {
      if (guardCount == GUARD_WIN) { memmove(guardDist, guardDist + 1, sizeof(float) * (GUARD_WIN - 1)); guardCount--; }
      guardDist[guardCount++] = g;
    }
  }
  bool close = readingSaysOverFull();            // water inside the sensor's blind zone: far over full
  // Compare averages, not single readings, so normal sensor noise never looks like "rising".
  float nowLevel = guardCount >= 5 ? median5(guardDist + guardCount - 5) : NAN;   // last ~1.5 min
  if (guardFired && !close && !isnan(nowLevel) && nowLevel >= S.stopCm + 2.0f) {
    guardFired = false; guardFromFullStop = false;   // level is back below full: re-arm
    addLog("Overflow guard re-armed (level back below full)");
  }
  // our "tank full" stop only stands in for the guard's press for 6 minutes (long enough to see
  // whether it worked); after that a new hand start gets its own press
  if (guardFired && guardFromFullStop && now - guardFiredMs > 360000UL) { guardFired = false; guardFromFullStop = false; }
  bool over = close || (!isnan(nowLevel) && nowLevel <= S.stopCm - 1.0f);   // 39 cm and closer
  if (!over) { guardOverSinceMs = 0; return false; }
  // right after our own OFF press the pipe can still drain a little into the tank: give it 2 minutes
  if (lastOffPressMs != 0 && now - lastOffPressMs < 120000UL) { guardOverSinceMs = 0; return false; }

  // still rising: the last 1.5 minutes are GUARD_RISE_CM higher than the 1.5 minutes 4 minutes ago
  bool rising = close;
  if (!rising && guardCount == GUARD_WIN) {
    float thenLevel = median5(guardDist);
    rising = (thenLevel - nowLevel) >= GUARD_RISE_CM;
  }
  if (!rising) { guardOverSinceMs = 0; return false; }
  if (guardOverSinceMs == 0) guardOverSinceMs = now;
  if (now - guardOverSinceMs < (unsigned long)S.stopConfirmS * 1000UL) {
    pendingText = "Overflow - pressing OFF in " + String((S.stopConfirmS * 1000UL - (now - guardOverSinceMs)) / 1000 + 1) + " s";
    return false;
  }

  if (!guardFired) {
    guardFired = true;
    guardFiredMs = now;
    guardFromFullStop = false;
    if (close) addLog("Overflow guard: water in sensor blind zone - pressing OFF");
    else addLog("Overflow guard: %.1f cm and rising, pump marked OFF - pressing OFF", nowLevel);
    requestStop("overflow guard");
    return true;
  }
  // pressed once already and it is still climbing 4 minutes later: alarm, but no more presses
  if (now - guardFiredMs > 240000UL) {
    raiseAlarm("Overflow: OFF pressed but level still rising - check starter");
  }
  return false;
}

void runLogic() {
  unsigned long now = millis();
  pendingText = "";
  bool usable = readingUsable();

  if (pumpOn) {
    startCondSinceMs = 0;

    // scheduled run finished
    if (scheduleUntilMs != 0 && (long)(scheduleUntilMs - now) <= 0) {
      requestStop("schedule finished");
      return;
    }

    // forced run finished
    if (overrideUntilMs != 0 && !overrideActive()) {
      requestStop("forced run time over");
      return;
    }

    // full -> stop (not during a forced run)
    if (!overrideActive()) {
      bool full = (usable && sensDist <= S.stopCm) || readingSaysOverFull();
      if (full) {
        if (stopCondSinceMs == 0) stopCondSinceMs = now;
        unsigned long held = now - stopCondSinceMs;
        if (held >= (unsigned long)S.stopConfirmS * 1000UL) { requestStop("tank full"); return; }
        pendingText = "Stopping (full) in " + String((S.stopConfirmS * 1000UL - held) / 1000 + 1) + " s";
      } else stopCondSinceMs = 0;
    }

    // sensor silent while running -> stop (forced runs are already time-limited)
    if (!overrideActive() && !sensorFresh()) {
      raiseAlarm("Sensor offline while pump running - pump stopped");
      requestStop("sensor offline");
      return;
    }

    // max run time
    if (now - pumpSinceMs > (unsigned long)S.maxRunMin * 60000UL) {
      raiseAlarm("Max run time reached - pump stopped");
      requestStop("max run time");
      return;
    }

    // level must keep rising (dry run / no water supply / broken pipe)
    if (!overrideActive() && usable) {
      if (noRiseRefDist < 0) { noRiseRefDist = sensDist; noRiseRefMs = now; }
      else if (noRiseRefDist - sensDist >= S.noRiseCm) { noRiseRefDist = sensDist; noRiseRefMs = now; }
      else if (now - noRiseRefMs > (unsigned long)S.noRiseMin * 60000UL) {
        raiseAlarm("Water level not rising - check pump / supply");
        requestStop("level not rising");
        return;
      }
    }
    return;
  }

  // ---- pump believed OFF ----
  stopCondSinceMs = 0;

  if (servoBusy()) return;                       // let a press finish before judging the level again
  if (overflowGuard(now)) return;

  // someone started the pump by hand? One sample a minute from the last good reading; bad or late
  // readings leave a gap instead of wiping the history (the surface is choppy while water pours in).
  // Skipped after the overflow guard pressed OFF: it must not turn into a second press.
  if (!guardFired && now - lastMinuteMs >= 60000UL) {
    lastMinuteMs = now;
    if (minuteCount == HAND_WIN + 1) {
      memmove(minuteDist, minuteDist + 1, sizeof(float) * HAND_WIN);
      minuteCount--;
    }
    minuteDist[minuteCount++] = recentOkDist(45000UL);
    bool rising = handStartSeen();               // steady climb (fills handRise)
    float last = minuteDist[minuteCount - 1];
    if (!rising || isnan(last)) otherPipeLogged = false;
    // Up to otherPipeMaxPct the other pipe can fill the tank on its own: just note it.
    // A steady climb past it can only be the pump, started by hand: track it as ON so it stops at full.
    // Above the full mark the overflow guard is in charge (one press only), so don't track it here.
    if (rising && !isnan(last)) {
      float pct = pctOf(last);
      if (pct <= S2.otherPipeMaxPct || !S2.handDetect) {
        if (!otherPipeLogged && handRise >= HAND_RISE_CM) {
          otherPipeLogged = true;
          addLog("Level rising with pump OFF (other pipe?) - now %.0f%%", pct);
        }
      } else if (last > S.stopCm && handRise >= 1.5f) {
        pumpOn = true; pumpSinceMs = now; pumpReason = "detected running (started by hand?)";
        noRiseRefDist = last; noRiseRefMs = now; runStartDist = last;
        runSrc = SRC_HAND;
        addEvent(true, SRC_HAND);
        addLog("Rising past %d%% with pump OFF: hand start, tracking it as ON", (int)S2.otherPipeMaxPct);
        minuteCount = 0; guardCount = 0; otherPipeLogged = false;
        return;
      }
    }
  }

  if (!S.autoEnabled) { startCondSinceMs = 0; return; }
  if (alarmMsg.length()) { startCondSinceMs = 0; pendingText = "Auto paused - clear the alarm"; return; }
  if (!usable) { startCondSinceMs = 0; return; }

  if (sensDist >= S.startCm) {
    if (inQuietHours()) { startCondSinceMs = 0; pendingText = "Low, but quiet hours - waiting"; return; }
    if (startCondSinceMs == 0) startCondSinceMs = now;
    unsigned long held = now - startCondSinceMs;
    if (held >= (unsigned long)S.startConfirmS * 1000UL) {
      requestStart("auto, level low");
      startCondSinceMs = 0;
    } else {
      pendingText = "Starting (low) in " + String((S.startConfirmS * 1000UL - held) / 1000 + 1) + " s";
    }
  } else {
    startCondSinceMs = 0;
  }
}

// ======================= SETTINGS STORAGE =======================
void saveSettings() {
  prefs.putBytes("s", &S, sizeof(S));
}

void loadSettings() {
  defaultSettings();
  if (prefs.getBytesLength("s") == sizeof(S)) prefs.getBytes("s", &S, sizeof(S));
  defaultSettings2();
  if (prefs.getBytesLength("s2") == sizeof(S2)) prefs.getBytes("s2", &S2, sizeof(S2));
  defaultTank2();
  if (prefs.getBytesLength("t2") == sizeof(TK2)) prefs.getBytes("t2", &TK2, sizeof(TK2));
}

void saveSettings2() { prefs.putBytes("s2", &S2, sizeof(S2)); }

void settingsToJson(JsonObject o) {
  o["emptyCm"] = S.emptyCm;  o["fullCm"] = S.fullCm;  o["startCm"] = S.startCm;  o["stopCm"] = S.stopCm;
  o["nearCm"] = S.nearCm;  o["startConfirmS"] = S.startConfirmS;  o["stopConfirmS"] = S.stopConfirmS;
  o["autoEnabled"] = S.autoEnabled;  o["maxRunMin"] = S.maxRunMin;  o["noRiseMin"] = S.noRiseMin;
  o["noRiseCm"] = S.noRiseCm;  o["sensorTimeoutS"] = S.sensorTimeoutS;  o["overrideMaxMin"] = S.overrideMaxMin;
  o["quietEnabled"] = S.quietEnabled;  o["quietStart"] = S.quietStart;  o["quietEnd"] = S.quietEnd;
  o["restAngle"] = S.restAngle;  o["pressOnAngle"] = S.pressOnAngle;  o["pressOffAngle"] = S.pressOffAngle;
  o["pressHoldMs"] = S.pressHoldMs;  o["buzzerEnabled"] = S.buzzerEnabled;
  o["handDetect"] = S2.handDetect;  o["otherPipeMaxPct"] = S2.otherPipeMaxPct;
  JsonObject t2 = o["t2"].to<JsonObject>();
  t2["enabled"] = TK2.enabled;  t2["emptyCm"] = TK2.emptyCm;  t2["fullCm"] = TK2.fullCm;
  t2["diaCm"] = TK2.diaCm;  t2["lowPct"] = TK2.lowPct;
  JsonArray a = o["schedules"].to<JsonArray>();
  for (int i = 0; i < S.schedCount; i++) {
    JsonObject e = a.add<JsonObject>();
    e["m"] = S.sched[i].minute; e["d"] = S.sched[i].durMin; e["e"] = S.sched[i].en;
  }
}

// returns "" if OK, otherwise the problem
String applySettings(JsonObject o) {
  Settings n = S;
  Settings2 n2 = S2;
  if (o["handDetect"].is<bool>()) n2.handDetect = o["handDetect"];
  if (o["otherPipeMaxPct"].is<int>()) {
    int p = o["otherPipeMaxPct"];
    if (p < 50 || p > 99) return "Other-pipe level must be 50-99%";
    n2.otherPipeMaxPct = p;
  }
  if (o["emptyCm"].is<float>()) n.emptyCm = o["emptyCm"];
  if (o["fullCm"].is<float>()) n.fullCm = o["fullCm"];
  if (o["startCm"].is<float>()) n.startCm = o["startCm"];
  if (o["stopCm"].is<float>()) n.stopCm = o["stopCm"];
  if (o["nearCm"].is<float>()) n.nearCm = o["nearCm"];
  if (o["startConfirmS"].is<int>()) n.startConfirmS = o["startConfirmS"];
  if (o["stopConfirmS"].is<int>()) n.stopConfirmS = o["stopConfirmS"];
  if (o["autoEnabled"].is<bool>()) n.autoEnabled = o["autoEnabled"];
  if (o["maxRunMin"].is<int>()) n.maxRunMin = o["maxRunMin"];
  if (o["noRiseMin"].is<int>()) n.noRiseMin = o["noRiseMin"];
  if (o["noRiseCm"].is<float>()) n.noRiseCm = o["noRiseCm"];
  if (o["sensorTimeoutS"].is<int>()) n.sensorTimeoutS = o["sensorTimeoutS"];
  if (o["overrideMaxMin"].is<int>()) n.overrideMaxMin = o["overrideMaxMin"];
  if (o["quietEnabled"].is<bool>()) n.quietEnabled = o["quietEnabled"];
  if (o["quietStart"].is<int>()) n.quietStart = o["quietStart"];
  if (o["quietEnd"].is<int>()) n.quietEnd = o["quietEnd"];
  if (o["restAngle"].is<int>()) n.restAngle = o["restAngle"];
  if (o["pressOnAngle"].is<int>()) n.pressOnAngle = o["pressOnAngle"];
  if (o["pressOffAngle"].is<int>()) n.pressOffAngle = o["pressOffAngle"];
  if (o["pressHoldMs"].is<int>()) n.pressHoldMs = o["pressHoldMs"];
  if (o["buzzerEnabled"].is<bool>()) n.buzzerEnabled = o["buzzerEnabled"];
  if (o["schedules"].is<JsonArray>()) {
    JsonArray a = o["schedules"].as<JsonArray>();
    if (a.size() > MAX_SCHED) return "At most 6 schedules";
    n.schedCount = 0;
    for (JsonObject e : a) {
      int m = e["m"] | -1, d = e["d"] | 0;
      if (m < 0 || m >= 1440) return "Schedule time out of range";
      if (d < 1 || d > 240) return "Schedule length must be 1-240 min";
      n.sched[n.schedCount].minute = m;
      n.sched[n.schedCount].durMin = d;
      n.sched[n.schedCount].en = e["e"] | true;
      n.schedCount++;
    }
  }

  Tank2Settings nt = TK2;
  if (o["t2"].is<JsonObject>()) {
    JsonObject t = o["t2"].as<JsonObject>();
    if (t["enabled"].is<bool>()) nt.enabled = t["enabled"];
    if (t["emptyCm"].is<float>()) nt.emptyCm = t["emptyCm"];
    if (t["fullCm"].is<float>()) nt.fullCm = t["fullCm"];
    if (t["diaCm"].is<float>()) nt.diaCm = t["diaCm"];
    int low = t["lowPct"] | (int)nt.lowPct;
    if (low < 1 || low > 90) return "Tank 2: low level must be 1-90%";
    nt.lowPct = low;
    if (!(nt.fullCm >= 20)) return "Tank 2: full distance can't be under 20 cm (sensor blind zone)";
    if (!(nt.emptyCm >= nt.fullCm + 5)) return "Tank 2: empty distance must be at least 5 cm more than full";
    if (!(nt.emptyCm <= 450)) return "Tank 2: the sensor can't measure past 450 cm";
    if (!(nt.diaCm >= 20 && nt.diaCm <= 2000)) return "Tank 2: diameter must be 20-2000 cm";
  }

  if (n.fullCm < 20) return "Full distance can't be under 20 cm (sensor blind zone)";
  if (!(n.fullCm < n.emptyCm)) return "Full distance must be less than empty distance";
  if (!(n.stopCm >= n.fullCm - 5 && n.stopCm < n.startCm)) return "Stop distance must be near full and below start distance";
  if (!(n.startCm > n.stopCm + 5 && n.startCm <= n.emptyCm)) return "Start distance must be between stop and empty";
  if (n.startConfirmS < 5 || n.startConfirmS > 600) return "Start confirm time must be 5-600 s";
  if (n.stopConfirmS < 1 || n.stopConfirmS > 60) return "Stop confirm time must be 1-60 s";
  if (n.maxRunMin < 1 || n.maxRunMin > 600) return "Max run time must be 1-600 min";
  if (n.noRiseMin < 2 || n.noRiseMin > 120) return "No-rise time must be 2-120 min";
  if (n.sensorTimeoutS < 15 || n.sensorTimeoutS > 600) return "Sensor timeout must be 15-600 s";
  if (n.overrideMaxMin < 1 || n.overrideMaxMin > 30) return "Forced run limit must be 1-30 min";
  if (n.quietStart >= 1440 || n.quietEnd >= 1440) return "Quiet hours out of range";
  if (n.restAngle > 180 || n.pressOnAngle > 180 || n.pressOffAngle > 180) return "Servo angles must be 0-180";
  if (n.pressHoldMs < 200 || n.pressHoldMs > 3000) return "Press hold must be 200-3000 ms";

  bool restChanged = n.restAngle != S.restAngle;
  S = n;
  saveSettings();
  S2 = n2;
  saveSettings2();
  if (memcmp(&nt, &TK2, sizeof(TK2)) != 0) {
    TK2 = nt;
    prefs.putBytes("t2", &TK2, sizeof(TK2));
    t2LowSinceMs = 0;
    if (t2Level() > TK2.lowPct) t2Low = false;    // judge "low" again with the new numbers
  }
  if (restChanged) { enqueue(SV_REST_ON); enqueue(SV_REST_OFF); }
  addLog("Settings saved");
  return "";
}

// ======================= HTTP =======================
// ======================= INTERNET LINK (optional) =======================
// Lets the app reach this board from anywhere through your own small server (see server/ in the repo).
// The board always calls out and waits for work, so the router needs no open port. The address and key
// come from the app (Settings -> Connection), so there is nothing to fill in here.
// This whole section is the same in both sketches.
//
// The network part runs in its own task on the other core, because a secure connection can take seconds.
// It never touches the pump or the readings: it leaves the request in clPath/clBody, and loop() answers it.

// Root certificates of Let's Encrypt (ISRG) and Google Trust Services, so the board only talks to the real server
const char CLOUD_ROOTS[] = R"PEM(
-----BEGIN CERTIFICATE-----
MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw
TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh
cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4
WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu
ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY
MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc
h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+
0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U
A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW
T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH
B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC
B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv
KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn
OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn
jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw
qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI
rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV
HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq
hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL
ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ
3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK
NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5
ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur
TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC
jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc
oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq
4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA
mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d
emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=
-----END CERTIFICATE-----
-----BEGIN CERTIFICATE-----
MIICGzCCAaGgAwIBAgIQQdKd0XLq7qeAwSxs6S+HUjAKBggqhkjOPQQDAzBPMQsw
CQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJuZXQgU2VjdXJpdHkgUmVzZWFyY2gg
R3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBYMjAeFw0yMDA5MDQwMDAwMDBaFw00
MDA5MTcxNjAwMDBaME8xCzAJBgNVBAYTAlVTMSkwJwYDVQQKEyBJbnRlcm5ldCBT
ZWN1cml0eSBSZXNlYXJjaCBHcm91cDEVMBMGA1UEAxMMSVNSRyBSb290IFgyMHYw
EAYHKoZIzj0CAQYFK4EEACIDYgAEzZvVn4CDCuwJSvMWSj5cz3es3mcFDR0HttwW
+1qLFNvicWDEukWVEYmO6gbf9yoWHKS5xcUy4APgHoIYOIvXRdgKam7mAHf7AlF9
ItgKbppbd9/w+kHsOdx1ymgHDB/qo0IwQDAOBgNVHQ8BAf8EBAMCAQYwDwYDVR0T
AQH/BAUwAwEB/zAdBgNVHQ4EFgQUfEKWrt5LSDv6kviejM9ti6lyN5UwCgYIKoZI
zj0EAwMDaAAwZQIwe3lORlCEwkSHRhtFcP9Ymd70/aTSVaYgLXTWNLxBo1BfASdW
tL4ndQavEi51mI38AjEAi/V3bNTIZargCyzuFJ0nN6T5U6VR5CmD1/iQMVtCnwr1
/q4AaOeMSQ+2b1tbFfLn
-----END CERTIFICATE-----
-----BEGIN CERTIFICATE-----
MIIFVzCCAz+gAwIBAgINAgPlk28xsBNJiGuiFzANBgkqhkiG9w0BAQwFADBHMQsw
CQYDVQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZpY2VzIExMQzEU
MBIGA1UEAxMLR1RTIFJvb3QgUjEwHhcNMTYwNjIyMDAwMDAwWhcNMzYwNjIyMDAw
MDAwWjBHMQswCQYDVQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZp
Y2VzIExMQzEUMBIGA1UEAxMLR1RTIFJvb3QgUjEwggIiMA0GCSqGSIb3DQEBAQUA
A4ICDwAwggIKAoICAQC2EQKLHuOhd5s73L+UPreVp0A8of2C+X0yBoJx9vaMf/vo
27xqLpeXo4xL+Sv2sfnOhB2x+cWX3u+58qPpvBKJXqeqUqv4IyfLpLGcY9vXmX7w
Cl7raKb0xlpHDU0QM+NOsROjyBhsS+z8CZDfnWQpJSMHobTSPS5g4M/SCYe7zUjw
TcLCeoiKu7rPWRnWr4+wB7CeMfGCwcDfLqZtbBkOtdh+JhpFAz2weaSUKK0Pfybl
qAj+lug8aJRT7oM6iCsVlgmy4HqMLnXWnOunVmSPlk9orj2XwoSPwLxAwAtcvfaH
szVsrBhQf4TgTM2S0yDpM7xSma8ytSmzJSq0SPly4cpk9+aCEI3oncKKiPo4Zor8
Y/kB+Xj9e1x3+naH+uzfsQ55lVe0vSbv1gHR6xYKu44LtcXFilWr06zqkUspzBmk
MiVOKvFlRNACzqrOSbTqn3yDsEB750Orp2yjj32JgfpMpf/VjsPOS+C12LOORc92
wO1AK/1TD7Cn1TsNsYqiA94xrcx36m97PtbfkSIS5r762DL8EGMUUXLeXdYWk70p
aDPvOmbsB4om3xPXV2V4J95eSRQAogB/mqghtqmxlbCluQ0WEdrHbEg8QOB+DVrN
VjzRlwW5y0vtOUucxD/SVRNuJLDWcfr0wbrM7Rv1/oFB2ACYPTrIrnqYNxgFlQID
AQABo0IwQDAOBgNVHQ8BAf8EBAMCAYYwDwYDVR0TAQH/BAUwAwEB/zAdBgNVHQ4E
FgQU5K8rJnEaK0gnhS9SZizv8IkTcT4wDQYJKoZIhvcNAQEMBQADggIBAJ+qQibb
C5u+/x6Wki4+omVKapi6Ist9wTrYggoGxval3sBOh2Z5ofmmWJyq+bXmYOfg6LEe
QkEzCzc9zolwFcq1JKjPa7XSQCGYzyI0zzvFIoTgxQ6KfF2I5DUkzps+GlQebtuy
h6f88/qBVRRiClmpIgUxPoLW7ttXNLwzldMXG+gnoot7TiYaelpkttGsN/H9oPM4
7HLwEXWdyzRSjeZ2axfG34arJ45JK3VmgRAhpuo+9K4l/3wV3s6MJT/KYnAK9y8J
ZgfIPxz88NtFMN9iiMG1D53Dn0reWVlHxYciNuaCp+0KueIHoI17eko8cdLiA6Ef
MgfdG+RCzgwARWGAtQsgWSl4vflVy2PFPEz0tv/bal8xa5meLMFrUKTX5hgUvYU/
Z6tGn6D/Qqc6f1zLXbBwHSs09dR2CQzreExZBfMzQsNhFRAbd03OIozUhfJFfbdT
6u9AWpQKXCBfTkBdYiJ23//OYb2MI3jSNwLgjt7RETeJ9r/tSQdirpLsQBqvFAnZ
0E6yove+7u7Y/9waLd64NnHi/Hm3lCXRSHNboTXns5lndcEZOitHTtNCjv0xyBZm
2tIMPNuzjsmhDYAPexZ3FL//2wmUspO8IFgV6dtxQ/PeEMMA3KgqlbbC1j+Qa3bb
bP6MvPJwNQzcmRk13NfIRmPVNnGuV/u3gm3c
-----END CERTIFICATE-----
-----BEGIN CERTIFICATE-----
MIICCTCCAY6gAwIBAgINAgPlwGjvYxqccpBQUjAKBggqhkjOPQQDAzBHMQswCQYD
VQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZpY2VzIExMQzEUMBIG
A1UEAxMLR1RTIFJvb3QgUjQwHhcNMTYwNjIyMDAwMDAwWhcNMzYwNjIyMDAwMDAw
WjBHMQswCQYDVQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZpY2Vz
IExMQzEUMBIGA1UEAxMLR1RTIFJvb3QgUjQwdjAQBgcqhkjOPQIBBgUrgQQAIgNi
AATzdHOnaItgrkO4NcWBMHtLSZ37wWHO5t5GvWvVYRg1rkDdc/eJkTBa6zzuhXyi
QHY7qca4R9gq55KRanPpsXI5nymfopjTX15YhmUPoYRlBtHci8nHc8iMai/lxKvR
HYqjQjBAMA4GA1UdDwEB/wQEAwIBhjAPBgNVHRMBAf8EBTADAQH/MB0GA1UdDgQW
BBSATNbrdP9JNqPV2Py1PsVq8JQdjDAKBggqhkjOPQQDAwNpADBmAjEA6ED/g94D
9J+uHXqnLrmvT/aDHQ4thQEd0dlq7A/Cr8deVl5c1RxYIigL9zC2L7F8AjEA8GE8
p/SgguMh1YQdc4acLa/KNJvxn7kjNuK8YAOdgLOaVsjh4rsUecrNIdSUtUlD
-----END CERTIFICATE-----
)PEM";

struct ApiRoute { const char *path; HTTPMethod method; void (*fn)(); bool internet; };   // internet: allowed from outside
extern const ApiRoute ROUTES[];
extern const int ROUTE_COUNT;

enum { CL_IDLE, CL_ASK, CL_RUN, CL_DONE };                         // whose turn it is with the request below
enum { CLOUD_OFF, CLOUD_WAITING, CLOUD_UP, CLOUD_BAD_KEY };
std::atomic<int> clStage{CL_IDLE}, clState{CLOUD_OFF};
std::atomic<uint32_t> clGen{0};                                    // bumped when the address or key changes
String clPath, clBody, clOut;
int  clMethod = 0, clCode = 0;
bool clServing = false;                                            // loop() is answering the internet link
String cloudUrl, cloudKey, cloudId;                                // only loop() uses these
TaskHandle_t clTask = nullptr;

// ---- one way to read a request and answer it, for the web server and the internet link alike
void cors() {
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.sendHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
  server.sendHeader("Access-Control-Allow-Headers", "Content-Type");
}

void sendText(int code, const String &out) {
  if (clServing) { clCode = code; clOut = out; return; }
  cors();
  server.send(code, "application/json", out);
}

void sendJson(int code, JsonDocument &doc) {
  String out; serializeJson(doc, out);
  sendText(code, out);
}

void sendError(int code, const String &msg) {
  JsonDocument d; d["ok"] = false; d["error"] = msg;
  sendJson(code, d);
}

bool readBody(JsonDocument &doc) {
  if (clServing) return clBody.length() == 0 || !deserializeJson(doc, clBody);
  if (!server.hasArg("plain")) return true;  // empty body is fine
  return !deserializeJson(doc, server.arg("plain"));
}

// ?name=123 from the address, or fallback
uint32_t queryNum(const char *name, uint32_t fallback) {
  if (!clServing) return server.hasArg(name) ? strtoul(server.arg(name).c_str(), nullptr, 10) : fallback;
  size_t n = strlen(name);
  const char *q = strchr(clPath.c_str(), '?');
  while (q) {
    q++;
    if (!strncmp(q, name, n) && q[n] == '=') return strtoul(q + n + 1, nullptr, 10);
    q = strchr(q, '&');
  }
  return fallback;
}

void streamBegin() {
  if (clServing) { clCode = 200; clOut = ""; return; }
  cors();
  server.setContentLength(CONTENT_LENGTH_UNKNOWN);
  server.send(200, "application/json", "");
}
void streamPart(const String &part) { if (clServing) clOut += part; else server.sendContent(part); }
void streamEnd() { if (!clServing) server.sendContent(""); }

// Called from loop(): runs the waiting internet request with the same code as a home one.
void cloudServe() {
  int want = CL_ASK;
  if (!clStage.compare_exchange_strong(want, CL_RUN)) return;
  clOut = ""; clCode = 404;
  if (clPath == "#cfg") {
    clOut = cloudUrl + "\n" + cloudKey; clCode = 200;
  } else {
    const char *p = clPath.c_str();
    size_t n = strcspn(p, "?");
    clServing = true;
    bool found = false;
    for (int i = 0; i < ROUTE_COUNT && !found; i++) {
      const ApiRoute &a = ROUTES[i];
      if (a.internet && (int)a.method == clMethod && strlen(a.path) == n && !strncmp(a.path, p, n)) { found = true; a.fn(); }
    }
    if (!found) sendError(404, "not available over the internet");
    clServing = false;
  }
  clStage.store(CL_DONE);
}

// ---- everything from here to cloudTask() runs in the network task
WiFiClientSecure cwTls;
HTTPClient cwHttp;
String cwUrl, cwKey, cwOut, cwReplyId;
int cwCode = 0, cwFails = 0;
uint32_t cwGen = 0;

// Hands a request to loop() and waits for the answer.
bool cloudAsk(int method, const String &path, const String &body, String &out, int &code) {
  clMethod = method; clPath = path; clBody = body;
  clStage.store(CL_ASK);
  unsigned long t0 = millis();
  while (clStage.load() != CL_DONE) {
    int ask = CL_ASK;
    if (millis() - t0 > 8000UL && clStage.compare_exchange_strong(ask, CL_IDLE)) return false;   // not started: take it back
    delay(5);
  }
  out = clOut; code = clCode; clOut = "";
  clStage.store(CL_IDLE);
  return true;
}

// One question to the server: hands over the last answer (or the present status) and waits up to ~20 s for
// the next request. Returns how long to pause before the next one.
unsigned long cloudStep() {
  if (WiFi.status() != WL_CONNECTED) { cwTls.stop(); cwReplyId = ""; if (cwUrl.length()) clState.store(CLOUD_WAITING); return 1000; }
  uint32_t gen = clGen.load();
  if (cwGen != gen) {
    String cfg; int code;
    if (!cloudAsk(HTTP_GET, "#cfg", "", cfg, code)) return 1000;
    int nl = cfg.indexOf('\n');
    cwUrl = cfg.substring(0, nl); cwKey = cfg.substring(nl + 1);
    cwGen = gen; cwReplyId = ""; cwFails = 0;
    cwTls.stop();
    clState.store(cwUrl.length() ? CLOUD_WAITING : CLOUD_OFF);
  }
  if (cwUrl.length() == 0) return 1000;
  if (cwReplyId.length() == 0 && !cloudAsk(HTTP_GET, "/api/status", "", cwOut, cwCode)) return 1000;

  cwTls.setCACert(CLOUD_ROOTS);
  cwHttp.setReuse(true);                         // one secure connection for many questions
  cwHttp.setConnectTimeout(8000);
  cwHttp.setTimeout(30000);
  if (!cwHttp.begin(cwTls, cwUrl + "/device/poll")) return 10000;
  cwHttp.addHeader("Content-Type", "application/json");
  cwHttp.addHeader("X-Key", cwKey);
  cwHttp.addHeader("X-Device", CLOUD_NAME);
  if (cwReplyId.length()) { cwHttp.addHeader("X-Reply-Id", cwReplyId); cwHttp.addHeader("X-Reply-Code", String(cwCode)); }
  int code = cwHttp.POST(cwOut);
  String next;
  if (code == 200) next = cwHttp.getString();
  cwHttp.end();

  if (code != 200 && code != 204) {
    cwTls.stop();
    clState.store(code == 401 ? CLOUD_BAD_KEY : CLOUD_WAITING);
    cwFails++;
    if (cwReplyId.length() && cwFails == 1 && code < 0) return 200;   // the line dropped: hand the answer over once more
    cwReplyId = "";
    return code == 401 ? 60000UL : min(60000UL, 1000UL << min(cwFails, 6));
  }
  clState.store(CLOUD_UP);
  cwFails = 0; cwReplyId = "";
  if (code == 204) return 10;                    // nothing to do

  JsonDocument d;
  if (deserializeJson(d, next)) return 1000;
  String path = d["path"] | "", body = d["body"] | "", method = d["method"] | "";
  cwReplyId = d["rid"] | "";
  uint32_t at = d["at"] | 0U, now = (uint32_t)time(nullptr);
  bool post = method == "POST";
  // A command that got stuck on the way must not start the pump later. Stopping is always fine.
  if (post && path != "/api/pump/stop" && at > 0 && now > 1700000000UL && now > at + 15) {
    cwOut = "{\"ok\":false,\"error\":\"This command arrived too late, so nothing was done.\"}"; cwCode = 408;
  } else if (!cloudAsk(post ? HTTP_POST : HTTP_GET, path, body, cwOut, cwCode)) {
    cwOut = "{\"ok\":false,\"error\":\"The board is busy, nothing was done.\"}"; cwCode = 503;
  }
  return 10;
}

void cloudTask(void *) { for (;;) delay(cloudStep()); }

// ---- settings
void startCloud() {
  if (clTask == nullptr && cloudUrl.length()) xTaskCreatePinnedToCore(cloudTask, "cloud", 12288, nullptr, 1, &clTask, 0);
}

void loadCloud() {
  cloudUrl = prefs.getString("clUrl", ""); cloudKey = prefs.getString("clKey", ""); cloudId = prefs.getString("clId", "");
  clGen++;
  startCloud();
}

void cloudToJson(JsonObject o) {
  o["on"] = cloudUrl.length() > 0;
  o["up"] = clState.load() == CLOUD_UP;
  o["badKey"] = clState.load() == CLOUD_BAD_KEY;
  o["id"] = cloudId;                             // which pairing this is; says nothing about the key itself
}

void handleGetCloud() { JsonDocument d; cloudToJson(d.to<JsonObject>()); d["url"] = cloudUrl; sendJson(200, d); }

// {"url":"https://...","key":"64 hex digits","id":"..."}   an empty url switches the link off
void handlePostCloud() {
  JsonDocument b;
  if (!readBody(b)) { sendError(400, "bad json"); return; }
  String url = b["url"] | "", key = b["key"] | "", id = b["id"] | "";
  if (url.length() && (!url.startsWith("https://") || url.length() > 120 || key.length() != 64 || id.length() > 16)) {
    sendError(400, "bad server address or key"); return;
  }
  if (url.length() == 0) { key = ""; id = ""; }
  cloudUrl = url; cloudKey = key; cloudId = id;
  prefs.putString("clUrl", url); prefs.putString("clKey", key); prefs.putString("clId", id);
  clGen++;
  startCloud();
  JsonDocument d; d["ok"] = true; sendJson(200, d);
}

void handleHello() {
  JsonDocument d;
  d["device"] = "tank-pump-controller"; d["version"] = FW_VERSION; d["name"] = HOSTNAME;
  sendJson(200, d);
}

String roofIp;

void handleStatus() {
  JsonDocument d;
  unsigned long now = millis();

  JsonObject p = d["pump"].to<JsonObject>();
  p["on"] = pumpOn;
  p["runningS"] = pumpOn ? (now - pumpSinceMs) / 1000 : 0;
  p["reason"] = pumpReason;
  p["forced"] = overrideActive();
  p["forcedLeftS"] = overrideActive() ? (overrideUntilMs - now) / 1000 : 0;
  p["busy"] = servoBusy();
  p["scheduleLeftS"] = (pumpOn && scheduleUntilMs != 0) ? (long)(scheduleUntilMs - now) / 1000 : 0;
  float runMin = (now - pumpSinceMs) / 60000.0f;
  if (pumpOn && readingUsable() && runStartDist < 0) runStartDist = sensDist;
  p["riseCmPerMin"] = (pumpOn && readingUsable() && runStartDist > 0 && runMin >= 2)
                        ? (runStartDist - sensDist) / runMin : -1.0f;

  JsonObject l = d["level"].to<JsonObject>();
  l["dist"] = sensDist;
  l["state"] = everHeardSensor ? sensState : String("none");
  l["usable"] = readingUsable();
  l["percent"] = (readingUsable() || readingSaysOverFull()) ? (readingSaysOverFull() ? 100.0f : levelPercent()) : -1.0f;
  l["waterCm"] = readingUsable() ? max(0.0f, S.emptyCm - sensDist) : -1.0f;
  l["ageS"] = everHeardSensor ? (now - sensLastMs) / 1000 : -1;
  l["spread"] = sensSpread;
  l["good"] = sensGood;
  l["sensorRssi"] = sensRssi;
  l["online"] = sensorFresh();

  JsonObject t2 = d["tank2"].to<JsonObject>();
  t2["enabled"] = TK2.enabled;
  t2["present"] = t2Heard;                       // false = roof board still has firmware 1.x
  t2["online"] = t2Online();
  t2["state"] = t2Heard ? t2State : String("none");
  t2["dist"] = t2Usable() ? t2Dist : -1.0f;
  t2["usable"] = t2Usable() || t2Close();
  t2["percent"] = t2Level();
  t2["capacityL"] = t2CapacityL();
  t2["ageS"] = t2Heard ? (long)((now - t2LastMs) / 1000) : -1L;
  t2["spread"] = t2Spread;
  t2["good"] = t2Good;
  t2["low"] = t2Low;
  float rate = t2RateCmH();
  if (!isnan(rate)) t2["rateCmH"] = rate;        // left out until it is known
  t2["emptyCm"] = TK2.emptyCm;  t2["fullCm"] = TK2.fullCm;  t2["diaCm"] = TK2.diaCm;  t2["lowPct"] = TK2.lowPct;

  JsonObject a = d["auto"].to<JsonObject>();
  a["enabled"] = S.autoEnabled;
  a["pending"] = pendingText;
  a["quietNow"] = inQuietHours();

  d["alarm"] = alarmMsg;
  d["alarmTime"] = (long)alarmTime;
  time_t t; time(&t);
  d["time"] = timeValid() ? (long)t : 0;
  d["uptimeS"] = now / 1000;
  d["fw"] = FW_VERSION;
  d["filledAt"] = (long)filledAt;                // last time the roof board filled a gap
  d["rssi"] = WiFi.RSSI();
  d["roofIp"] = roofIp;                          // so the app can ask the roof board itself when this one is off
  cloudToJson(d["cloud"].to<JsonObject>());
  JsonObject th = d["thresholds"].to<JsonObject>();
  th["emptyCm"] = S.emptyCm; th["fullCm"] = S.fullCm; th["startCm"] = S.startCm;
  th["stopCm"] = S.stopCm; th["nearCm"] = S.nearCm; th["overrideMaxMin"] = S.overrideMaxMin;
  sendJson(200, d);
}

void handleSensorPost() {
  JsonDocument b;
  if (!readBody(b)) { sendError(400, "bad json"); return; }
  sensState = b["state"] | "none";
  sensDist = b["dist"] | -1.0f;
  sensSpread = b["spread"] | 0.0f;
  sensGood = b["good"] | 0;
  sensRssi = b["rssi"] | 0;
  sensLastMs = millis();
  roofIp = server.client().remoteIP().toString();
  if (!everHeardSensor) addLog("Sensor node connected");
  everHeardSensor = true;
  if (sensState == "ok") { sensLastOkMs = millis(); lastOkDist = sensDist; }
  if (b["t2"].is<JsonObject>()) {
    JsonObject t = b["t2"].as<JsonObject>();
    t2State = t["state"] | "none";
    t2Dist = t["dist"] | -1.0f;
    t2Spread = t["spread"] | 0.0f;
    t2Good = t["good"] | 0;
    t2LastMs = millis();
    t2Heard = true;
    if (t2State == "ok" && t2Dist > 0) { t2LastOkMs = millis(); t2OkDist = t2Dist; }
  }
  uint32_t roofTime = b["time"] | 0U;
  if (!clockValid() && roofTime > 1700000000U) { // no internet time here: take the roof board's clock
    struct timeval tv = { (time_t)roofTime, 0 };
    settimeofday(&tv, nullptr);
    addLog("Clock set from the roof board");
  }
  JsonDocument d; d["ok"] = true;
  d["boot"] = bootId;
  d["time"] = clockValid() ? (uint32_t)time(nullptr) : 0U;
  // The roof board keeps a copy of the tank sizes, so it can show levels by itself while this board is off.
  JsonObject c = d["cfg"].to<JsonObject>();
  c["e1"] = S.emptyCm; c["f1"] = S.fullCm; c["s1"] = S.startCm; c["p1"] = S.stopCm; c["on2"] = TK2.enabled;
  c["e2"] = TK2.emptyCm; c["f2"] = TK2.fullCm; c["d2"] = TK2.diaCm; c["low"] = TK2.lowPct;
  sendJson(200, d);
}

void handleStart() {
  JsonDocument b;
  if (!readBody(b)) { sendError(400, "bad json"); return; }
  bool force = b["force"] | false;
  int minutes = b["minutes"] | 0;

  if (pumpOn) { sendError(409, "Pump is already running"); return; }

  bool full = readingSaysOverFull() || (readingUsable() && sensDist <= S.fullCm);
  bool near = !full && readingUsable() && sensDist <= S.fullCm + S.nearCm;
  bool noSensor = !readingUsable() && !readingSaysOverFull();

  if (!force) {
    if (full || noSensor) {
      JsonDocument d; d["ok"] = false;
      d["needConfirm"] = full ? "full" : "nosensor";
      d["message"] = full
        ? "Tank is already full. Continuing WILL make the tank overflow."
        : "No reliable reading from the tank sensor. The pump can't stop by itself at full.";
      d["maxMinutes"] = S.overrideMaxMin;
      sendJson(409, d);
      return;
    }
    if (near) {
      JsonDocument d; d["ok"] = false; d["needConfirm"] = "near";
      d["message"] = "Tank is nearly full (" + String(sensDist, 0) + " cm). It will stop automatically at full.";
      sendJson(409, d);
      return;
    }
  }

  if (full || noSensor) {
    if (minutes < 1) minutes = 1;
    if (minutes > S.overrideMaxMin) minutes = S.overrideMaxMin;
    overrideUntilMs = millis() + (unsigned long)minutes * 60000UL;
    if (overrideUntilMs == 0) overrideUntilMs = 1;
    addLog("Forced start for %d min (%s)", minutes, full ? "tank full" : "no sensor");
    requestStart(String("manual, forced ") + minutes + " min");
  } else {
    overrideUntilMs = 0;
    requestStart("manual");
  }
  JsonDocument d; d["ok"] = true;
  sendJson(200, d);
}

void handleStop() {
  requestStop("manual");
  scheduleUntilMs = 0;
  JsonDocument d; d["ok"] = true;
  sendJson(200, d);
}

void handleAssume() {
  JsonDocument b;
  if (!readBody(b)) { sendError(400, "bad json"); return; }
  bool on = b["on"] | false;
  bool wasOn = pumpOn;
  pumpOn = on;
  if (on) { pumpSinceMs = millis(); pumpReason = "set from app"; noRiseRefDist = -1; runStartDist = -1; }
  else { overrideUntilMs = 0; }
  if (on != wasOn) { addEvent(on, SRC_MARKED); runSrc = on ? SRC_MARKED : SRC_NONE; }
  minuteCount = 0;
  guardCount = 0; guardOverSinceMs = 0;
  addLog("Pump state corrected from app: %s", on ? "ON" : "OFF");
  JsonDocument d; d["ok"] = true;
  sendJson(200, d);
}

void handleAuto() {
  JsonDocument b;
  if (!readBody(b)) { sendError(400, "bad json"); return; }
  S.autoEnabled = b["enabled"] | S.autoEnabled;
  saveSettings();
  addLog("Auto mode %s", S.autoEnabled ? "ON" : "OFF");
  JsonDocument d; d["ok"] = true; d["enabled"] = S.autoEnabled;
  sendJson(200, d);
}

void handleClearAlarm() {
  if (alarmMsg.length()) addLog("Alarm cleared");
  alarmMsg = ""; alarmTime = 0;
  JsonDocument d; d["ok"] = true;
  sendJson(200, d);
}

void handleTestOff() {
  if (servoBusy()) { sendError(409, "Servo busy"); return; }
  pumpReason = "test press";
  enqueue(SV_PRESS_OFF);
  JsonDocument d; d["ok"] = true;
  sendJson(200, d);
}

void handleGetSettings() {
  JsonDocument d;
  settingsToJson(d.to<JsonObject>());
  sendJson(200, d);
}

void handlePostSettings() {
  JsonDocument b;
  if (!readBody(b)) { sendError(400, "bad json"); return; }
  String err = applySettings(b.as<JsonObject>());
  if (err.length()) { sendError(400, err); return; }
  JsonDocument d; d["ok"] = true;
  settingsToJson(d["settings"].to<JsonObject>());
  sendJson(200, d);
}

void handleResetSettings() {
  defaultSettings(); saveSettings();
  defaultSettings2(); saveSettings2();
  addLog("Settings reset to defaults (tank 2 setup kept)");
  JsonDocument d; d["ok"] = true;
  sendJson(200, d);
}

void handleLog() {
  JsonDocument d;
  JsonArray arr = d["entries"].to<JsonArray>();
  for (int i = 0; i < logCount; i++) {
    int idx = (logHead - 1 - i + LOG_SIZE) % LOG_SIZE;   // newest first
    JsonObject e = arr.add<JsonObject>();
    e["t"] = (long)logBuf[idx].t;
    e["up"] = logBuf[idx].up;
    e["msg"] = logBuf[idx].msg;
  }
  d["uptimeS"] = millis() / 1000;
  sendJson(200, d);
}

void handleNotFound() {
  if (server.method() == HTTP_OPTIONS) { cors(); server.send(204); return; }
  sendError(404, "not found");
}

// ======================= HISTORY: RECORD / SAVE / SERVE =======================
uint32_t slotStart = 0;
int      filledCount = 0;                        // points taken in the current hand-over
bool     slotPump = false;
uint8_t  slotSrc = SRC_NONE;
float    slotSum = 0;
int      slotN = 0;
unsigned long lastSlotSampleMs = 0, lastHistSaveMs = 0;

float slotSum2 = 0;
int   slotN2 = 0;

uint16_t toMm(float cm) { return cm > 0 ? (uint16_t)constrain((long)lroundf(cm * 10.0f), 1L, 65000L) : 0; }

HistPoint &histAt(int i) { return hist[(histHead - histCount + i + HIST_MAX) % HIST_MAX]; }   // 0 = oldest

// Puts a point in time order. If that slot already exists only its missing readings are filled in,
// so a point can be offered twice without harm. Returns true if anything changed.
bool insertPoint(uint32_t t, uint16_t mm1, uint16_t mm2, uint8_t flags) {
  int pos = histCount - 1;
  while (pos >= 0 && histAt(pos).t > t) pos--;
  if (pos >= 0 && histAt(pos).t == t) {
    HistPoint &p = histAt(pos);
    bool changed = false;
    if (p.distMm == 0 && mm1) { p.distMm = mm1; changed = true; }
    if (p.dist2Mm == 0 && mm2) { p.dist2Mm = mm2; changed = true; }
    if (changed) histDirty = true;
    return changed;
  }
  if (histCount == HIST_MAX) {
    if (pos < 0) return false;                   // older than the whole week we keep
    histCount--; pos--;                          // drop the oldest
  }
  histHead = (histHead + 1) % HIST_MAX;
  histCount++;
  for (int j = histCount - 1; j > pos + 1; j--) histAt(j) = histAt(j - 1);
  HistPoint &p = histAt(pos + 1);
  p.t = t; p.distMm = mm1; p.flags = flags; p.dist2Mm = mm2;
  histDirty = true;
  return true;
}

// Called every 500 ms: averages the level over each 5-minute slot and notes if the pump ran in it.
void histTick() {
  if (!clockValid()) return;                     // wait for the clock (NTP) after boot
  uint32_t t = (uint32_t)time(nullptr);
  uint32_t slot = t - (t % HIST_STEP_S);
  if (slotStart == 0) slotStart = slot;
  if (pumpOn) { slotPump = true; slotSrc = runSrc; }
  if (millis() - lastSlotSampleMs >= 10000UL) {
    lastSlotSampleMs = millis();
    float d = recentOkDist(15000UL);
    if (!isnan(d)) { slotSum += d; slotN++; }
    float d2 = t2Close() ? 24.0f : (t2OkDist > 0 && millis() - t2LastOkMs < 15000UL ? t2OkDist : NAN);
    if (!isnan(d2) && (!TK2.enabled || d2 <= TK2.emptyCm + 25)) { slotSum2 += d2; slotN2++; }
  }
  if (slot != slotStart) {
    if (slot > slotStart && slot - slotStart <= 2 * HIST_STEP_S) {   // skip if the clock jumped
      uint8_t flags = (slotPump ? FLAG_PUMP : 0) | (uint8_t)(slotSrc << 4);
      insertPoint(slotStart, slotN ? toMm(slotSum / slotN) : 0, slotN2 ? toMm(slotSum2 / slotN2) : 0, flags);
    }
    slotStart = slot; slotPump = pumpOn; slotSrc = pumpOn ? runSrc : SRC_NONE; slotSum = 0; slotN = 0;
    slotSum2 = 0; slotN2 = 0;
  }
}

// POST /api/backfill  {"points":[[t,tank1Mm,tank2Mm],..],"more":true}
// The roof board sends what it remembered (up to 12 h) after this board was off or unreachable.
// It only ever fills the graph: these old readings never reach the pump logic.
void handleBackfill() {
  JsonDocument b;
  if (!readBody(b) || !b["points"].is<JsonArray>()) { sendError(400, "bad json"); return; }
  uint32_t now = (uint32_t)time(nullptr);
  int taken = 0;
  for (JsonArray a : b["points"].as<JsonArray>()) {
    uint32_t t = a[0] | 0U;
    long mm1 = a[1] | 0L, mm2 = a[2] | 0L;
    t -= t % HIST_STEP_S;
    if (t < 1700000000U) continue;
    if (clockValid() && (t + HIST_STEP_S > now + 120 || t + 13UL * 3600UL < now)) continue;   // future or too old
    if (clockValid() && t == slotStart) continue;                                            // still being measured here
    if (mm1 < (S.fullCm - 15) * 10 || mm1 > (S.emptyCm + 25) * 10) mm1 = 0;                  // same limits as live readings
    if (mm2 < 200 || mm2 > (TK2.enabled ? TK2.emptyCm + 25 : 450.0f) * 10) mm2 = 0;
    if (mm1 == 0 && mm2 == 0) continue;
    if (insertPoint(t, mm1, mm2, FLAG_WAS_OFF)) taken++;
  }
  filledCount += taken;
  if (taken) filledAt = time(nullptr);
  if (!(b["more"] | false)) {
    if (filledCount > 0) { addLog("Roof board filled in %d missed points (%d min)", filledCount, filledCount * 5); histSaveSoon = true; }
    filledCount = 0;
  }
  JsonDocument d; d["ok"] = true; d["taken"] = taken;
  sendJson(200, d);
}

const uint32_t HIST_MAGIC_V1 = 0x31484141;        // "AAH1", firmware 1.4: tank 1 only
const uint32_t HIST_MAGIC = 0x32484141;           // "AAH2"

void saveHistory() {
  if (!histFsOk || !histDirty) return;
  File f = LittleFS.open("/hist.tmp", "w");
  if (!f) return;
  uint32_t hdr[3] = { HIST_MAGIC, (uint32_t)histCount, (uint32_t)evtCount };
  f.write((const uint8_t *)hdr, sizeof(hdr));
  for (int i = 0; i < histCount; i++) {
    const HistPoint &p = hist[(histHead - histCount + i + HIST_MAX) % HIST_MAX];
    f.write((const uint8_t *)&p, sizeof(p));
  }
  for (int i = 0; i < evtCount; i++) {
    const PumpEvent &e = evts[(evtHead - evtCount + i + EVT_MAX) % EVT_MAX];
    f.write((const uint8_t *)&e, sizeof(e));
  }
  size_t expect = sizeof(hdr) + histCount * sizeof(HistPoint) + evtCount * sizeof(PumpEvent);
  bool ok = f.size() == expect;
  f.close();
  if (!ok) { LittleFS.remove("/hist.tmp"); return; }
  LittleFS.remove("/hist.bin");
  LittleFS.rename("/hist.tmp", "/hist.bin");
  histDirty = false;
}

// This board lost power while the pump was marked ON: end that run at the last thing we know,
// otherwise the graph would show the pump running all night.
void closeOpenRun() {
  if (evtCount == 0) return;
  const PumpEvent last = evts[(evtHead - 1 + EVT_MAX) % EVT_MAX];
  if (!last.on) return;
  uint32_t end = last.t + 60;
  if (histCount > 0 && histAt(histCount - 1).t + HIST_STEP_S > end) end = histAt(histCount - 1).t + HIST_STEP_S;
  evts[evtHead] = { end, 0, SRC_STARTUP };
  evtHead = (evtHead + 1) % EVT_MAX;
  if (evtCount < EVT_MAX) evtCount++;
  histDirty = true;
}

void loadHistory() {
  histFsOk = LittleFS.begin(true);               // formats the storage area on first use
  if (!histFsOk) { addLog("No flash storage: history kept in memory only"); return; }
  File f = LittleFS.open("/hist.bin", "r");
  if (!f) return;
  uint32_t hdr[3];
  bool okHdr = f.read((uint8_t *)hdr, sizeof(hdr)) == sizeof(hdr) && hdr[1] <= (uint32_t)HIST_MAX && hdr[2] <= (uint32_t)EVT_MAX;
  bool v1 = okHdr && hdr[0] == HIST_MAGIC_V1;     // keep the week recorded by the old firmware
  size_t rec = v1 ? sizeof(HistPointV1) : sizeof(HistPoint);
  if (okHdr && (v1 || hdr[0] == HIST_MAGIC) &&
      f.size() == sizeof(hdr) + hdr[1] * rec + hdr[2] * sizeof(PumpEvent)) {
    for (uint32_t i = 0; i < hdr[1]; i++) { hist[i].dist2Mm = 0; f.read((uint8_t *)&hist[i], rec); }
    for (uint32_t i = 0; i < hdr[2]; i++) f.read((uint8_t *)&evts[i], sizeof(PumpEvent));
    histCount = hdr[1]; histHead = histCount % HIST_MAX;
    evtCount = hdr[2];  evtHead = evtCount % EVT_MAX;
    addLog("History restored: %d points, %d pump events", histCount, evtCount);
    closeOpenRun();
  }
  f.close();
}

// GET /api/history?since=<epoch>  ->  {"step":300,"now":..,"points":[[t,distMm,flags,dist2Mm],..],"events":[[t,on,src],..]}
// Streamed in pieces so a full week never needs one big block of memory.
void handleHistory() {
  uint32_t since = queryNum("since", 0);
  int left = clServing ? 500 : HIST_MAX;         // over the internet in pieces, to go easy on memory
  bool more = false;
  streamBegin();
  String buf;
  buf.reserve(1400);
  buf = "{\"step\":" + String(HIST_STEP_S) + ",\"now\":" + String((uint32_t)time(nullptr)) +
        ",\"emptyCm\":" + String(S.emptyCm, 1) + ",\"fullCm\":" + String(S.fullCm, 1) +
        ",\"t2\":{\"enabled\":" + (TK2.enabled ? "true" : "false") + ",\"emptyCm\":" + String(TK2.emptyCm, 1) + ",\"fullCm\":" + String(TK2.fullCm, 1) +
        ",\"diaCm\":" + String(TK2.diaCm, 1) + "},\"points\":[";
  bool first = true;
  for (int i = 0; i < histCount; i++) {
    const HistPoint &p = hist[(histHead - histCount + i + HIST_MAX) % HIST_MAX];
    if (p.t < since) continue;
    if (left-- <= 0) { more = true; break; }
    if (!first) buf += ',';
    first = false;
    buf += '['; buf += String(p.t); buf += ','; buf += String(p.distMm); buf += ','; buf += String(p.flags); buf += ',';
    buf += String(p.dist2Mm); buf += ']';
    if (buf.length() > 1200) { streamPart(buf); buf = ""; }
  }
  buf += "],\"events\":[";
  first = true;
  for (int i = 0; i < evtCount; i++) {
    const PumpEvent &e = evts[(evtHead - evtCount + i + EVT_MAX) % EVT_MAX];
    if (e.t < since) continue;
    if (!first) buf += ',';
    first = false;
    buf += '['; buf += String(e.t); buf += ','; buf += String(e.on); buf += ','; buf += String(e.src); buf += ']';
    if (buf.length() > 1200) { streamPart(buf); buf = ""; }
  }
  buf += "],\"more\":"; buf += more ? "true}" : "false}";
  streamPart(buf);
  streamEnd();
}

// ======================= WHAT THE APP CAN ASK =======================
// true = also over the internet link. Readings and keys are only ever taken on the home network.
const ApiRoute ROUTES[] = {
  { "/api/hello",          HTTP_GET,  handleHello,         true  },
  { "/api/status",         HTTP_GET,  handleStatus,        true  },
  { "/api/pump/start",     HTTP_POST, handleStart,         true  },
  { "/api/pump/stop",      HTTP_POST, handleStop,          true  },
  { "/api/pump/assume",    HTTP_POST, handleAssume,        true  },
  { "/api/auto",           HTTP_POST, handleAuto,          true  },
  { "/api/alarm/clear",    HTTP_POST, handleClearAlarm,    true  },
  { "/api/servo/test-off", HTTP_POST, handleTestOff,       true  },
  { "/api/settings",       HTTP_GET,  handleGetSettings,   true  },
  { "/api/settings",       HTTP_POST, handlePostSettings,  true  },
  { "/api/settings/reset", HTTP_POST, handleResetSettings, true  },
  { "/api/log",            HTTP_GET,  handleLog,           true  },
  { "/api/history",        HTTP_GET,  handleHistory,       true  },
  { "/api/sensor",         HTTP_POST, handleSensorPost,    false },
  { "/api/backfill",       HTTP_POST, handleBackfill,      false },
  { "/api/cloud",          HTTP_GET,  handleGetCloud,      false },
  { "/api/cloud",          HTTP_POST, handlePostCloud,     false },
};
const int ROUTE_COUNT = sizeof(ROUTES) / sizeof(ROUTES[0]);

// ======================= WIFI =======================
void connectWifi() {
  WiFi.setHostname(HOSTNAME);   // must come before WiFi.mode() on newer ESP32 cores
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  Serial.print("Connecting to WiFi");
  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 20000) { delay(500); Serial.print("."); }
  Serial.println();
  if (WiFi.status() == WL_CONNECTED) {
    Serial.print("Connected. Controller address: http://"); Serial.println(WiFi.localIP());
  } else {
    Serial.println("WiFi not connected yet - retrying in background");
  }
  WiFi.setSleep(false);
}

// ======================= SETUP / LOOP =======================
void setup() {
  Serial.begin(115200);
  delay(300);
  pinMode(BUZZER_PIN, OUTPUT); buzzerSilence();
  pinMode(LED_PIN, OUTPUT);    digitalWrite(LED_PIN, LOW);

  for (int i = 0; i < MAX_SCHED; i++) lastFiredDay[i] = -1;
  prefs.begin("pump", false);
  loadSettings();
  bootId = esp_random() | 1;

  ESP32PWM::allocateTimer(0);
  // park both servos at rest, one after the other
  enqueue(SV_REST_ON);
  enqueue(SV_REST_OFF);

  connectWifi();
  configTime(19800, 0, "pool.ntp.org", "time.google.com");   // IST = UTC+5:30

  if (MDNS.begin(HOSTNAME)) MDNS.addService("http", "tcp", 80);

  for (int i = 0; i < ROUTE_COUNT; i++) server.on(ROUTES[i].path, ROUTES[i].method, ROUTES[i].fn);
  server.onNotFound(handleNotFound);
  server.begin();

  addLog("Controller started (fw %s)", FW_VERSION);
  loadHistory();
  loadCloud();
  soundBoot();
  // We can't know the starter's real state after a reboot; press OFF once to be sure.
  pumpReason = "startup safety";
  enqueue(SV_PRESS_OFF);
}

void loop() {
  server.handleClient();
  cloudServe();
  serviceServo();

  static unsigned long lastLogic = 0;
  if (millis() - lastLogic >= 500) { lastLogic = millis(); runSchedules(); runLogic(); t2Tick(); histTick(); }

  // save the history to flash every 10 minutes and after each pump switch
  // (never in the middle of a servo press or a tune)
  if ((histSaveSoon || millis() - lastHistSaveMs >= 600000UL) && !servoBusy() && melody == nullptr) {
    lastHistSaveMs = millis(); histSaveSoon = false; saveHistory();
  }

  static int shownCloud = CLOUD_OFF;
  int cloudNow = clState.load();
  if (cloudNow != shownCloud) {
    if (cloudNow == CLOUD_UP) addLog("Internet link is up");
    else if (cloudNow == CLOUD_BAD_KEY) addLog("Internet link refused: wrong key");
    else if (shownCloud == CLOUD_UP) addLog(cloudNow == CLOUD_OFF ? "Internet link switched off" : "Internet link lost, retrying");
    shownCloud = cloudNow;
  }

  // LED: solid = pump on, blinking = alarm, off = idle
  static unsigned long lastBlink = 0; static bool blink = false;
  if (alarmMsg.length()) {
    if (millis() - lastBlink > 400) { lastBlink = millis(); blink = !blink; digitalWrite(LED_PIN, blink); }
  } else digitalWrite(LED_PIN, pumpOn ? HIGH : LOW);

  // alarm chirp every 15 s
  static unsigned long lastChirp = 0;
  if (alarmMsg.length() && millis() - lastChirp > 15000 && !servoBusy() && melody == nullptr) {
    lastChirp = millis(); soundAlarm();
  }
  serviceBuzzer();

  static unsigned long lastWifi = 0;
  if (millis() - lastWifi > 10000) {
    lastWifi = millis();
    if (WiFi.status() != WL_CONNECTED) { Serial.println("WiFi lost - reconnecting"); WiFi.reconnect(); }
  }
}
