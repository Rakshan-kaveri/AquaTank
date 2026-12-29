/*
  TANK PUMP SYSTEM — ROOF SENSOR NODE (ESP32-DEVKIT-UE + two waterproof ultrasonic sensors)

  Job of this board
    - Measures the distance from each sensor to the water (filtered, glitch-resistant)
        Tank 1 = the main tank the pump fills        Tank 2 = second tank, level display only
    - Sends both readings to the ground-floor controller every 2 seconds over WiFi
    - Remembers the last 12 hours (one point every 5 minutes). When the ground board has been off,
      e.g. overnight, it gets the missing points as soon as it is back, so the graphs have no gap
    - Finds the controller automatically by its name "tankpump" (no IP typing needed)
    - Gives the app levels, litres and the last 12 hours by itself, so they still show while the ground board
      is off. If the home WiFi is gone too, it opens its own hotspot for the app until the WiFi is back
    - Optional: can be reached from anywhere through your own small server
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
#include <atomic>
#include <Preferences.h>
#include <WiFiClientSecure.h>
#include "esp_timer.h"

const char *FW_VERSION = "2.1.0";
const char *CLOUD_NAME = "roof";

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
Preferences prefs;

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

// ======================= TANK SIZES =======================
// Set in the app and kept by the ground board, which sends them along with every answer. This copy is what lets
// the roof board turn centimetres into a level while the ground board is off.
struct Sizes { float e1, f1, s1, p1, e2, f2, d2; int32_t on2, low; int32_t known; };
Sizes Z = { 150, 40, 110, 40, 150, 30, 150, 0, 25, 0 };

void loadSizes() {
  Sizes t;
  if (prefs.getBytesLength("sizes") != sizeof(t)) return;
  prefs.getBytes("sizes", &t, sizeof(t));
  if (t.e1 > t.f1 && t.e2 > t.f2) Z = t;
}

void takeSizes(JsonObject c) {
  Sizes n = Z;
  n.e1 = c["e1"] | n.e1; n.f1 = c["f1"] | n.f1; n.s1 = c["s1"] | n.s1; n.p1 = c["p1"] | n.p1;
  n.e2 = c["e2"] | n.e2; n.f2 = c["f2"] | n.f2; n.d2 = c["d2"] | n.d2;
  n.on2 = (c["on2"] | false) ? 1 : 0; n.low = c["low"] | (int)n.low; n.known = 1;
  if (!(n.e1 > n.f1) || !(n.e2 > n.f2) || memcmp(&n, &Z, sizeof(n)) == 0) return;   // nonsense, or nothing new
  Z = n;
  prefs.putBytes("sizes", &Z, sizeof(Z));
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
  if (d["cfg"].is<JsonObject>()) takeSizes(d["cfg"].as<JsonObject>());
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

// ======================= WHAT THE APP CAN ASK =======================
// Same shape as the ground board's answers, so the app reads both the same way.
void handleHello() {
  JsonDocument d;
  d["device"] = "tank-roof-sensor"; d["version"] = FW_VERSION; d["name"] = HOSTNAME;
  sendJson(200, d);
}

float pctOf(const Probe &p, float emptyCm, float fullCm) {
  if (p.state == ST_TOO_CLOSE) return 100;
  if (p.state != ST_OK || p.distanceCm > emptyCm + 25) return -1;
  float v = 100.0f * (emptyCm - p.distanceCm) / (emptyCm - fullCm);
  return constrain(v, 0.0f, 100.0f);
}

// How fast tank 2 changes, from the remembered points: cm of water an hour, + = rising. NAN = not known yet.
float tank2Rate() {
  if (tank2.state != ST_OK) return NAN;
  uint32_t now = clockSet ? (uint32_t)time(nullptr) : millis() / 1000;
  for (int i = bufCount - 1; i >= 0; i--) {
    uint32_t mid = buf[i].t + SLOT_S / 2;
    if (mid > now) continue;
    uint32_t age = now - mid;
    if (age > 5400) break;
    if (age >= 1500 && buf[i].mm2) return (buf[i].mm2 / 10.0f - tank2.distanceCm) * 3600.0f / age;
  }
  return NAN;
}

void handleStatus() {
  uint32_t phone = queryNum("now", 0);
  if (!clServing && !clockSet && phone > CLOCK_OK && time(nullptr) < (time_t)CLOCK_OK) {   // no internet, no ground board: take the phone's clock
    struct timeval tv = { (time_t)phone, 0 };
    settimeofday(&tv, nullptr);
  }
  JsonDocument d;
  d["source"] = "roof";
  d["sizesKnown"] = Z.known != 0;
  d["groundOnline"] = groundOnline;
  JsonObject l = d["level"].to<JsonObject>();
  float p1 = pctOf(tank1, Z.e1, Z.f1);
  bool ok1 = tank1.state == ST_OK && p1 >= 0;
  probeToJson(l, tank1);
  l["usable"] = ok1; l["percent"] = p1; l["waterCm"] = ok1 ? max(0.0f, Z.e1 - tank1.distanceCm) : -1.0f;
  l["ageS"] = 0; l["online"] = true; l["sensorRssi"] = WiFi.RSSI();

  JsonObject t = d["tank2"].to<JsonObject>();
  float p2 = pctOf(tank2, Z.e2, Z.f2);
  probeToJson(t, tank2);
  t["enabled"] = Z.on2 != 0; t["present"] = true; t["online"] = true; t["usable"] = p2 >= 0; t["percent"] = p2; t["ageS"] = 0;
  t["low"] = Z.on2 != 0 && p2 >= 0 && p2 <= Z.low;
  float rate = tank2Rate();
  if (!isnan(rate)) t["rateCmH"] = rate;
  t["emptyCm"] = Z.e2; t["fullCm"] = Z.f2; t["diaCm"] = Z.d2; t["lowPct"] = Z.low;

  JsonObject th = d["thresholds"].to<JsonObject>();
  th["emptyCm"] = Z.e1; th["fullCm"] = Z.f1; th["startCm"] = Z.s1; th["stopCm"] = Z.p1;
  d["time"] = clockSet ? (uint32_t)time(nullptr) : 0U;
  d["uptimeS"] = millis() / 1000;
  d["fw"] = FW_VERSION;
  d["rssi"] = WiFi.RSSI();
  cloudToJson(d["cloud"].to<JsonObject>());
  sendJson(200, d);
}

// The last 12 hours, in the ground board's format. Flag 2 = nobody recorded what the pump did.
void handleHistory() {
  uint32_t since = queryNum("since", 0);
  streamBegin();
  String b; b.reserve(1400);
  b = "{\"step\":" + String(SLOT_S) + ",\"now\":" + String((uint32_t)time(nullptr)) +
      ",\"emptyCm\":" + String(Z.e1, 1) + ",\"fullCm\":" + String(Z.f1, 1) +
      ",\"t2\":{\"enabled\":" + (Z.on2 ? "true" : "false") + ",\"emptyCm\":" + String(Z.e2, 1) + ",\"fullCm\":" + String(Z.f2, 1) +
      ",\"diaCm\":" + String(Z.d2, 1) + "},\"points\":[";
  bool first = true;
  for (int i = 0; clockSet && i < bufCount; i++) {
    if (buf[i].t < since || buf[i].t < CLOCK_OK) continue;
    if (!first) b += ',';
    first = false;
    b += '['; b += String(buf[i].t); b += ','; b += String(buf[i].mm1); b += ",2,"; b += String(buf[i].mm2); b += ']';
    if (b.length() > 1200) { streamPart(b); b = ""; }
  }
  b += "],\"events\":[],\"more\":false}";
  streamPart(b);
  streamEnd();
}

// ======================= NIGHT HOTSPOT =======================
// When the home WiFi has been gone for a minute, the board opens its own network so the app can still read the
// levels at http://192.168.4.1. It closes as soon as the home WiFi is back. The password is made up by this
// board on its first start; the app fetches it over the home WiFi, so nobody has to type it.
const unsigned long AP_AFTER_MS = 60000;
String apName, apPass;
bool apOn = false;
unsigned long wifiGoneMs = 0, lastWifiTryMs = 0;

void loadHotspot() {
  char name[20];
  snprintf(name, sizeof(name), "AquaTank-%04X", (unsigned)((ESP.getEfuseMac() >> 32) & 0xFFFF));
  apName = name;
  apPass = prefs.getString("apPass", "");
  if (apPass.length() >= 8) return;
  const char *abc = "abcdefghjkmnpqrstuvwxyz23456789";   // no look-alikes, in case it has to be typed
  apPass = "";
  for (int i = 0; i < 12; i++) apPass += abc[esp_random() % 31];
  prefs.putString("apPass", apPass);
}

void handleAp() {
  JsonDocument d;
  d["ssid"] = apName; d["pass"] = apPass; d["on"] = apOn;
  sendJson(200, d);
}

void wifiTick() {
  unsigned long now = millis();
  if (WiFi.status() == WL_CONNECTED) {
    wifiGoneMs = 0;
    if (apOn) {
      apOn = false;
      WiFi.softAPdisconnect(true);
      WiFi.mode(WIFI_STA);
      WiFi.setAutoReconnect(true);
      Serial.println("Home WiFi is back - hotspot closed");
    }
    return;
  }
  if (wifiGoneMs == 0) { wifiGoneMs = now ? now : 1; lastWifiTryMs = now; }
  if (!apOn && now - wifiGoneMs > AP_AFTER_MS) {
    WiFi.setAutoReconnect(false);                // looking for the home WiFi non-stop would keep kicking phones out
    WiFi.mode(WIFI_AP_STA);
    apOn = WiFi.softAP(apName.c_str(), apPass.c_str());
    lastWifiTryMs = now;
    Serial.printf("Home WiFi is gone - hotspot %s %s\n", apName.c_str(), apOn ? "open" : "failed");
    if (!apOn) wifiGoneMs = now ? now : 1;       // try again in a minute
    return;
  }
  // Each try interrupts the hotspot for a moment, so be patient while a phone is on it.
  unsigned long every = !apOn ? 10000UL : (WiFi.softAPgetStationNum() > 0 ? 300000UL : 120000UL);
  if (now - lastWifiTryMs > every) {
    lastWifiTryMs = now;
    if (apOn) WiFi.begin(WIFI_SSID, WIFI_PASS); else WiFi.reconnect();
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
          "<br>Clock: " + (clockSet ? "set" : "waiting") +
          "<br>Tank sizes: " + (Z.known ? "from the ground board" : "defaults, ground board not heard yet") +
          "<br>Internet link: " + (cloudUrl.length() == 0 ? "off" : clState.load() == CLOUD_UP ? "up" : clState.load() == CLOUD_BAD_KEY ? "wrong key" : "connecting") +
          "<br>Hotspot: " + apName + (apOn ? " (open)" : " (closed)") + "</p>";
  server.send(200, "text/html", html);
}

// true = also over the internet link
const ApiRoute ROUTES[] = {
  { "/api/hello",   HTTP_GET,  handleHello,     true  },
  { "/api/status",  HTTP_GET,  handleStatus,    true  },
  { "/api/history", HTTP_GET,  handleHistory,   true  },
  { "/api/cloud",   HTTP_GET,  handleGetCloud,  false },
  { "/api/cloud",   HTTP_POST, handlePostCloud, false },
  { "/api/ap",      HTTP_GET,  handleAp,        false },
};
const int ROUTE_COUNT = sizeof(ROUTES) / sizeof(ROUTES[0]);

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
  prefs.begin("roof", false);
  loadSizes();

  connectWifi();
  loadHotspot();                               // after WiFi: only then is the random generator truly random
  configTime(19800, 0, "pool.ntp.org", "time.google.com");   // IST = UTC+5:30
  MDNS.begin(HOSTNAME);
  findController();

  server.on("/", handleRoot);
  server.on("/api", handleApi);
  for (int i = 0; i < ROUTE_COUNT; i++) server.on(ROUTES[i].path, ROUTES[i].method, ROUTES[i].fn);
  server.begin();
  loadCloud();
}

void loop() {
  server.handleClient();
  cloudServe();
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

  wifiTick();
}
