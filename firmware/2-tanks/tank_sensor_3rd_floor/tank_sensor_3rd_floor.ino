/*
  TANK PUMP SYSTEM — ROOF SENSOR NODE (ESP32-DEVKIT-UE + two waterproof ultrasonic sensors)

  Job of this board
    - Measures the distance from each sensor to the water (filtered, glitch-resistant)
        Tank 1 = the main tank the pump fills        Tank 2 = second tank, level display only
    - Sends both readings to the ground-floor controller every 2 seconds over WiFi
    - Remembers the last 12 hours (one point every 5 minutes). When the ground board has been off,
      e.g. overnight, it gets the missing points as soon as it is back, so the graphs have no gap
    - Finds the controller automatically by its name "tankpump" (no IP typing needed)
    - Also shows its own readings at http://<this board's IP>/ for debugging

  Setup: copy secrets.example.h to secrets.h in this folder and fill it in.
  Libraries: ArduinoJson (version 7). Board: "ESP32 Dev Module"

  Wiring (both sensors are the same type)
                    Tank 1        Tank 2
    Sensor VCC      5V            5V
    Sensor GND      GND           GND
    Sensor TRIG     D5            D19
    Sensor ECHO     D18           D21     each through its own divider made of three 1k resistors:
                                          ECHO --1k-- pin --1k--1k-- GND   (about 3.3V at the pin)
  Tank 2 can stay unconnected: it then reports "noecho" and tank 1 works exactly as before.
*/

#include <WiFi.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include <HTTPClient.h>
#include <LittleFS.h>
#include <ArduinoJson.h>
#include <time.h>
#include <sys/time.h>
#include "esp_timer.h"

const char *FW_VERSION = "2.0.0";

// ======================= WIFI =======================
// Your WiFi name/password live in secrets.h (not in git). Copy secrets.example.h -> secrets.h and fill it in.
#include "secrets.h"
const char *WIFI_SSID = SECRET_WIFI_SSID;
const char *WIFI_PASS = SECRET_WIFI_PASS;
const char *HOSTNAME  = "tanksensor";
const char *CONTROLLER_NAME = "tankpump";     // ground-floor board's name
// The ground board's fixed IP from secrets.h (reserve it in your router). "" = find it by name (mDNS).
const char *CONTROLLER_IP_FALLBACK = SECRET_CONTROLLER_IP;

// ======================= SENSORS =======================
const int TRIG1_PIN = 5,  ECHO1_PIN = 18;    // tank 1 (unchanged)
const int TRIG2_PIN = 19, ECHO2_PIN = 21;    // tank 2

const float AIR_TEMP_C   = 30.0;
const float CAL1_SCALE   = 1.000, CAL1_OFFSET = 0.0;   // actual cm / shown cm (from a tape-measure check)
const float CAL2_SCALE   = 1.000, CAL2_OFFSET = 0.0;

const float BLIND_CM     = 25.0;
const float MAX_CM       = 450.0;
const int   PING_GAP_MS  = 100;     // each sensor pings this often; the two take turns, never together
const int   ECHO_WAIT_MS = 35;

const int   WINDOW       = 15;
const int   MIN_GOOD     = 8;
const float OUTLIER_CM   = 3.0;
const float SMOOTH       = 0.35;

const unsigned long SEND_EVERY_MS    = 2000;
const unsigned long OFFLINE_RETRY_MS = 10000;   // ground board off: knock less often, measure more
const int           OFFLINE_AFTER    = 5;       // failed sends in a row

enum State { ST_STARTING, ST_OK, ST_TOO_CLOSE, ST_NO_ECHO, ST_UNSTABLE };

struct Probe {
  int trig, echo;
  float calScale, calOffset;
  volatile int64_t riseUs, pulseUs;
  volatile bool echoDone;
  float samples[WINDOW];
  int   sampleIdx, samplesTaken;
  bool  waiting;
  unsigned long pingSentMs;
  State state;
  float distanceCm, spreadCm;
  int   goodCount, echoCount;
};
Probe tank1, tank2;

// One remembered 5-minute average per tank. 0 = no reading.
struct __attribute__((packed)) Slot { uint32_t t; uint16_t mm1; uint16_t mm2; };

void IRAM_ATTR echoIsr(void *arg) {
  Probe *p = (Probe *)arg;
  int64_t now = esp_timer_get_time();
  if (digitalRead(p->echo)) p->riseUs = now;
  else if (p->riseUs != 0) { p->pulseUs = now - p->riseUs; p->echoDone = true; }
}

// ======================= STATE =======================
WebServer server(80);

unsigned long lastPingMs = 0;
int turn = 0;                                  // whose ping is next

IPAddress controllerIp;
bool haveController = false;
unsigned long lastSendMs = 0, lastLookupMs = 0;
int sendFailures = 0;
bool groundOnline = false;
bool groundAway = false;                       // given up for now: retry every OFFLINE_RETRY_MS
unsigned long lastOkMs = 0;                    // last reading the ground board confirmed
String lastSendResult = "not sent yet";

const char *stateName(State s) {
  switch (s) {
    case ST_OK: return "ok";  case ST_TOO_CLOSE: return "close";
    case ST_NO_ECHO: return "noecho";  case ST_UNSTABLE: return "unstable";
    default: return "starting";
  }
}

// ======================= MEASUREMENT =======================
float speedCmPerUs() { return (331.3 + 0.606 * AIR_TEMP_C) / 10000.0; }

void setupProbe(Probe &p, int trig, int echo, float calScale, float calOffset) {
  p.trig = trig; p.echo = echo; p.calScale = calScale; p.calOffset = calOffset;
  p.riseUs = 0; p.pulseUs = 0; p.echoDone = false;
  p.sampleIdx = 0; p.samplesTaken = 0; p.waiting = false; p.pingSentMs = 0;
  p.state = ST_STARTING; p.distanceCm = -1; p.spreadCm = 0; p.goodCount = 0; p.echoCount = 0;
  for (int i = 0; i < WINDOW; i++) p.samples[i] = NAN;
  pinMode(trig, OUTPUT); digitalWrite(trig, LOW);
  pinMode(echo, INPUT_PULLDOWN);               // a sensor that isn't connected reads a clean "no echo"
  attachInterruptArg(digitalPinToInterrupt(echo), echoIsr, &p, CHANGE);
}

void sendPing(Probe &p) {
  p.riseUs = 0; p.pulseUs = 0; p.echoDone = false;
  digitalWrite(p.trig, LOW);  delayMicroseconds(4);
  digitalWrite(p.trig, HIGH); delayMicroseconds(20);
  digitalWrite(p.trig, LOW);
  p.waiting = true; p.pingSentMs = millis();
}

void storeSample(Probe &p, float v) {
  p.samples[p.sampleIdx] = v;
  p.sampleIdx = (p.sampleIdx + 1) % WINDOW;
  if (p.samplesTaken < WINDOW) p.samplesTaken++;
}

int cmpFloat(const void *a, const void *b) {
  float fa = *(const float *)a, fb = *(const float *)b;
  return (fa > fb) - (fa < fb);
}

void evaluate(Probe &p) {
  if (p.samplesTaken < WINDOW) return;
  float vals[WINDOW]; int n = 0, closeHits = 0;
  for (int i = 0; i < WINDOW; i++) {
    if (p.samples[i] == -2) closeHits++;
    else if (!isnan(p.samples[i])) vals[n++] = p.samples[i];
  }
  p.echoCount = n + closeHits;

  if (closeHits > WINDOW / 2) { p.state = ST_TOO_CLOSE; p.distanceCm = -1; p.goodCount = 0; return; }
  if (n < MIN_GOOD) { p.state = (p.echoCount < MIN_GOOD) ? ST_NO_ECHO : ST_UNSTABLE; p.goodCount = n; return; }

  qsort(vals, n, sizeof(float), cmpFloat);
  float median = (n % 2) ? vals[n / 2] : (vals[n / 2 - 1] + vals[n / 2]) / 2.0;
  float sum = 0, lo = 1e9, hi = -1e9; int good = 0;
  for (int i = 0; i < n; i++) {
    if (fabs(vals[i] - median) <= OUTLIER_CM) {
      sum += vals[i]; good++;
      if (vals[i] < lo) lo = vals[i];
      if (vals[i] > hi) hi = vals[i];
    }
  }
  p.goodCount = good;
  if (good < MIN_GOOD) { p.state = ST_UNSTABLE; return; }

  float avg = sum / good;
  p.spreadCm = hi - lo;
  if (p.distanceCm < 0 || fabs(avg - p.distanceCm) > 10) p.distanceCm = avg;
  else p.distanceCm += SMOOTH * (avg - p.distanceCm);
  p.state = ST_OK;
}

void collectEcho(Probe &p) {
  if (!p.waiting) return;
  if (p.echoDone) {
    p.waiting = false;
    float cm = (p.pulseUs * speedCmPerUs() / 2.0) * p.calScale + p.calOffset;
    if (cm < BLIND_CM) storeSample(p, -2);
    else if (cm > MAX_CM) storeSample(p, NAN);
    else storeSample(p, cm);
    evaluate(p);
  } else if (millis() - p.pingSentMs > (unsigned long)ECHO_WAIT_MS) {
    p.waiting = false; storeSample(p, NAN); evaluate(p);
  }
}

void serviceSensors() {
  collectEcho(tank1);
  collectEcho(tank2);
  // Turns of half the gap: each sensor still pings every PING_GAP_MS, and one never hears the other.
  if (!tank1.waiting && !tank2.waiting && millis() - lastPingMs >= (unsigned long)PING_GAP_MS / 2) {
    lastPingMs = millis();
    sendPing(turn == 0 ? tank1 : tank2);
    turn = 1 - turn;
  }
}

// ======================= 12-HOUR MEMORY =======================
// Rolling 5-minute averages, oldest dropped first. All of it is offered to the ground board after an
// outage; the ground board only takes the points it is missing, so sending one twice does no harm.
const uint32_t SLOT_S  = 300;
const int      BUF_MAX = 144;                  // 12 h x 12 points an hour
const uint32_t CLOCK_OK = 1700000000UL;
const uint32_t BUF_MAGIC = 0x31425441;         // "ATB1"
Slot buf[BUF_MAX];
int  bufCount = 0;                             // buf[0] is the oldest
bool clockSet = false;
bool fsOk = false, bufDirty = false;
uint32_t slotStart = 0;
bool  slotOpen = false;
float slotSum1 = 0, slotSum2 = 0;
int   slotN1 = 0, slotN2 = 0;
unsigned long lastSampleMs = 0, lastBufSaveMs = 0;

bool     needBackfill = false;
uint32_t backfillAfter = 0;                    // newest point the ground board already took
uint32_t groundBoot = 0;                       // changes every time the ground board restarts

void pushSlot(uint32_t t, float d1, float d2) {
  if (bufCount == BUF_MAX) { memmove(buf, buf + 1, sizeof(Slot) * (BUF_MAX - 1)); bufCount--; }
  Slot &s = buf[bufCount++];
  s.t = t;
  s.mm1 = d1 > 0 ? (uint16_t)lroundf(d1 * 10) : 0;
  s.mm2 = d2 > 0 ? (uint16_t)lroundf(d2 * 10) : 0;
  bufDirty = true;
}

// What to remember for a tank right now. Water inside the blind zone counts as just under BLIND_CM.
float memoryReading(const Probe &p) {
  if (p.state == ST_OK) return p.distanceCm;
  if (p.state == ST_TOO_CLOSE) return BLIND_CM - 1;
  return NAN;
}

void bufferTick() {
  uint32_t wall = (uint32_t)time(nullptr);
  bool ok = wall > CLOCK_OK;
  uint32_t up = millis() / 1000;
  if (ok && !clockSet) {
    // Until now points were stamped with seconds since power-up: move them to real time.
    clockSet = true;
    uint32_t shift = wall - up;
    for (int i = 0; i < bufCount; i++) if (buf[i].t < CLOCK_OK) { buf[i].t += shift; buf[i].t -= buf[i].t % SLOT_S; }
    if (slotOpen && slotStart < CLOCK_OK) { slotStart += shift; slotStart -= slotStart % SLOT_S; }
  }
  uint32_t t = clockSet ? wall : up;
  uint32_t slot = t - t % SLOT_S;
  if (!slotOpen) { slotOpen = true; slotStart = slot; }
  if (slot != slotStart) {
    // never store the same slot twice (points restored from flash are dated, new ones may not be yet)
    bool newer = bufCount == 0 || slotStart > buf[bufCount - 1].t || (slotStart < CLOCK_OK && buf[bufCount - 1].t > CLOCK_OK);
    if (slot > slotStart && newer && (slotN1 || slotN2))
      pushSlot(slotStart, slotN1 ? slotSum1 / slotN1 : -1, slotN2 ? slotSum2 / slotN2 : -1);
    slotStart = slot; slotSum1 = slotSum2 = 0; slotN1 = slotN2 = 0;
  }
  if (millis() - lastSampleMs >= 10000UL) {
    lastSampleMs = millis();
    float a = memoryReading(tank1), b = memoryReading(tank2);
    if (!isnan(a)) { slotSum1 += a; slotN1++; }
    if (!isnan(b)) { slotSum2 += b; slotN2++; }
  }
}

// Kept in flash only while the ground board is away, so a power cut in the night doesn't lose it.
void saveBuffer() {
  if (!fsOk || !bufDirty || !clockSet) return;
  File f = LittleFS.open("/buf.tmp", "w");
  if (!f) return;
  uint32_t hdr[2] = { BUF_MAGIC, (uint32_t)bufCount };
  size_t want = sizeof(hdr) + bufCount * sizeof(Slot);
  size_t got = f.write((const uint8_t *)hdr, sizeof(hdr)) + f.write((const uint8_t *)buf, bufCount * sizeof(Slot));
  f.close();
  if (got != want) { LittleFS.remove("/buf.tmp"); return; }
  LittleFS.remove("/buf.bin");
  LittleFS.rename("/buf.tmp", "/buf.bin");
  bufDirty = false;
}

void loadBuffer() {
  fsOk = LittleFS.begin(true);
  if (!fsOk || !LittleFS.exists("/buf.bin")) return;
  File f = LittleFS.open("/buf.bin", "r");
  if (!f) return;
  uint32_t hdr[2];
  if (f.read((uint8_t *)hdr, sizeof(hdr)) == sizeof(hdr) && hdr[0] == BUF_MAGIC && hdr[1] <= (uint32_t)BUF_MAX &&
      f.size() == sizeof(hdr) + hdr[1] * sizeof(Slot)) {
    f.read((uint8_t *)buf, hdr[1] * sizeof(Slot));
    bufCount = hdr[1];
    Serial.printf("Restored %d remembered points\n", bufCount);
  }
  f.close();
}

// ======================= TALK TO CONTROLLER =======================
void findController() {
  lastLookupMs = millis();
  if (strlen(CONTROLLER_IP_FALLBACK) > 0) {
    haveController = controllerIp.fromString(CONTROLLER_IP_FALLBACK);
    return;
  }
  IPAddress ip = MDNS.queryHost(CONTROLLER_NAME, 2000);
  if (ip != IPAddress(0, 0, 0, 0)) {
    controllerIp = ip; haveController = true;
    Serial.print("Found controller at "); Serial.println(ip);
  } else {
    Serial.println("Controller not found yet (is the ground board on?)");
  }
}

void probeToJson(JsonObject o, const Probe &p) {
  o["state"] = stateName(p.state);
  o["dist"] = (p.state == ST_OK) ? p.distanceCm : -1.0f;
  o["spread"] = p.spreadCm;
  o["good"] = p.goodCount;
  o["echoes"] = p.echoCount;
}

void buildJson(String &out) {
  JsonDocument d;
  probeToJson(d.to<JsonObject>(), tank1);         // tank 1 stays at the top level, as before
  probeToJson(d["t2"].to<JsonObject>(), tank2);
  d["rssi"] = WiFi.RSSI();
  d["uptimeS"] = millis() / 1000;
  d["fw"] = FW_VERSION;
  d["buffered"] = bufCount;
  d["time"] = clockSet ? (uint32_t)time(nullptr) : 0;
  serializeJson(d, out);
}

int post(const String &path, const String &body, String *reply) {
  HTTPClient http;
  http.setConnectTimeout(1500);
  http.setTimeout(1500);
  http.begin("http://" + controllerIp.toString() + path);
  http.addHeader("Content-Type", "application/json");
  int code = http.POST(body);
  if (reply && code == 200) *reply = http.getString();
  http.end();
  return code;
}

// Sends the next 24 remembered points. Called once per reading, so measuring never pauses for long.
void sendBackfillChunk() {
  if (!clockSet) return;                       // points aren't dated yet
  String body = "{\"points\":[";
  uint32_t oldest = (uint32_t)time(nullptr) - (uint32_t)BUF_MAX * SLOT_S - SLOT_S;
  uint32_t newest = 0; int n = 0; bool more = false;
  for (int i = 0; i < bufCount; i++) {
    if (buf[i].t <= backfillAfter || buf[i].t < oldest) continue;
    if (n == 24) { more = true; break; }
    if (n++) body += ',';
    body += '['; body += String(buf[i].t); body += ','; body += String(buf[i].mm1); body += ','; body += String(buf[i].mm2); body += ']';
    newest = buf[i].t;
  }
  if (n == 0) { needBackfill = false; return; }
  body += "],\"more\":"; body += more ? "true}" : "false}";
  int code = post("/api/backfill", body, nullptr);
  if (code == 200) {
    backfillAfter = newest;
    if (!more) { needBackfill = false; Serial.println("Ground board has the remembered readings"); }
  } else if (code == 404) {
    needBackfill = false;                      // ground firmware older than 2.0 can't take them
  }                                            // anything else: try the same points again next time
}

void onGroundReply(const String &reply) {
  JsonDocument d;
  if (deserializeJson(d, reply)) return;
  uint32_t t = d["time"] | 0U;
  if (!clockSet && t > CLOCK_OK) {             // no internet time here: take the ground board's clock
    struct timeval tv = { (time_t)t, 0 };
    settimeofday(&tv, nullptr);
  }
  uint32_t boot = d["boot"] | 0U;
  bool wasAway = !groundOnline && millis() - lastOkMs > 60000UL;
  if (boot != 0 && (boot != groundBoot || wasAway)) { needBackfill = true; backfillAfter = 0; }
  groundBoot = boot;
}

void sendReading() {
  if (WiFi.status() != WL_CONNECTED) { groundOnline = false; return; }
  if (!haveController) {
    groundOnline = false;
    if (millis() - lastLookupMs > 10000) findController();
    return;
  }
  // don't send until the first full window is measured
  if (tank1.state == ST_STARTING) return;

  String body, reply; buildJson(body);
  int code = post("/api/sensor", body, &reply);

  if (code == 200) {
    onGroundReply(reply);
    sendFailures = 0; lastSendResult = "ok"; groundOnline = true; groundAway = false; lastOkMs = millis();
    if (needBackfill) sendBackfillChunk();
  } else {
    sendFailures++;
    lastSendResult = "failed (" + String(code) + ")";
    if (sendFailures >= OFFLINE_AFTER) {
      if (!groundAway) Serial.println("Ground board is off - remembering readings until it is back");
      groundOnline = false; groundAway = true;
      sendFailures = 0;
      haveController = strlen(CONTROLLER_IP_FALLBACK) > 0;   // moved to a new IP? look it up again
    }
  }
}

// ======================= DEBUG PAGE =======================
void handleApi() {
  String body; buildJson(body);
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.send(200, "application/json", body);
}

void addProbeHtml(String &html, const char *name, const Probe &p) {
  html += String("<h3>") + name + "</h3><p style='font-size:42px;margin:0'>";
  html += (p.state == ST_OK) ? String(p.distanceCm, 1) + " cm" : String(stateName(p.state));
  html += "</p><p>Good pings: " + String(p.goodCount) + "/" + String(WINDOW) + "<br>Spread: " + String(p.spreadCm, 1) + " cm</p>";
}

void handleRoot() {
  String html = "<!doctype html><meta name=viewport content='width=device-width'>"
                "<meta http-equiv=refresh content=2><body style='font-family:sans-serif;padding:20px'>"
                "<h2>Tank sensors</h2>";
  addProbeHtml(html, "Tank 1", tank1);
  addProbeHtml(html, "Tank 2", tank2);
  html += "<p>WiFi: " + String(WiFi.RSSI()) + " dBm" +
          "<br>Controller: " + (haveController ? controllerIp.toString() : String("searching")) +
          "<br>Last send: " + lastSendResult +
          "<br>Remembered points: " + String(bufCount) + " of " + String(BUF_MAX) +
          (needBackfill ? " (sending)" : "") +
          "<br>Clock: " + (clockSet ? "set" : "waiting") + "</p>";
  server.send(200, "text/html", html);
}

// ======================= SETUP / LOOP =======================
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
    Serial.print("Connected. Sensor page: http://"); Serial.println(WiFi.localIP());
    Serial.printf("Signal: %d dBm\n", (int)WiFi.RSSI());
  } else Serial.println("WiFi not connected yet - retrying in background");
  WiFi.setSleep(false);
}

void setup() {
  Serial.begin(115200);
  delay(300);
  setupProbe(tank1, TRIG1_PIN, ECHO1_PIN, CAL1_SCALE, CAL1_OFFSET);
  setupProbe(tank2, TRIG2_PIN, ECHO2_PIN, CAL2_SCALE, CAL2_OFFSET);
  loadBuffer();

  connectWifi();
  configTime(19800, 0, "pool.ntp.org", "time.google.com");   // IST = UTC+5:30
  MDNS.begin(HOSTNAME);
  findController();

  server.on("/", handleRoot);
  server.on("/api", handleApi);
  server.begin();
}

void loop() {
  server.handleClient();
  serviceSensors();
  bufferTick();

  unsigned long every = groundAway ? OFFLINE_RETRY_MS : SEND_EVERY_MS;
  if (millis() - lastSendMs >= every) {
    lastSendMs = millis();
    sendReading();
    Serial.printf("Tank 1: %s %.1f cm | Tank 2: %s %.1f cm -> %s\n", stateName(tank1.state), tank1.distanceCm,
                  stateName(tank2.state), tank2.distanceCm, lastSendResult.c_str());
  }

  // Ground board away: keep a copy in flash every 30 minutes.
  if (!groundOnline && millis() - lastBufSaveMs >= 1800000UL) { lastBufSaveMs = millis(); saveBuffer(); }

  static unsigned long lastWifi = 0;
  if (millis() - lastWifi > 10000) {
    lastWifi = millis();
    if (WiFi.status() != WL_CONNECTED) { Serial.println("WiFi lost - reconnecting"); WiFi.reconnect(); }
  }
}
