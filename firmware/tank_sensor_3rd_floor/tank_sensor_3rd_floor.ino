/*
  TANK PUMP SYSTEM — 3RD-FLOOR SENSOR NODE (ESP32-DEVKIT-UE + waterproof ultrasonic sensor)

  Job of this board
    - Measures the distance from the sensor to the water (filtered, glitch-resistant)
    - Sends the reading to the ground-floor controller every 2 seconds over WiFi
    - Finds the controller automatically by its name "tankpump" (no IP typing needed)
    - Also shows its own reading at http://<this board's IP>/ for debugging

  Setup: copy secrets.example.h to secrets.h in this folder and fill it in.
  Libraries: ArduinoJson (version 7). Board: "ESP32 Dev Module"

  Wiring
    Sensor VCC  -> 5V
    Sensor GND  -> GND (shared with the ESP32)
    Sensor TRIG -> D5
    Sensor ECHO -> D18 through a divider made of three 1k resistors:
                   ECHO --1k-- D18 --1k--1k-- GND   (about 3.3V at D18)
*/

#include <WiFi.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include "esp_timer.h"

// ======================= WIFI =======================
// Your WiFi name/password live in secrets.h (not in git). Copy secrets.example.h -> secrets.h and fill it in.
#include "secrets.h"
const char *WIFI_SSID = SECRET_WIFI_SSID;
const char *WIFI_PASS = SECRET_WIFI_PASS;
const char *HOSTNAME  = "tanksensor";
const char *CONTROLLER_NAME = "tankpump";     // ground-floor board's name
// The ground board's fixed IP from secrets.h (reserve it in your router). "" = find it by name (mDNS).
const char *CONTROLLER_IP_FALLBACK = SECRET_CONTROLLER_IP;

// ======================= SENSOR =======================
const int TRIG_PIN = 5;
const int ECHO_PIN = 18;

const float AIR_TEMP_C   = 30.0;
const float CAL_SCALE    = 1.000;   // actual cm / shown cm (from a tape-measure check)
const float CAL_OFFSET   = 0.0;

const float BLIND_CM     = 25.0;
const float MAX_CM       = 450.0;
const int   PING_GAP_MS  = 100;
const int   ECHO_WAIT_MS = 35;

const int   WINDOW       = 15;
const int   MIN_GOOD     = 8;
const float OUTLIER_CM   = 3.0;
const float SMOOTH       = 0.35;

const unsigned long SEND_EVERY_MS = 2000;

enum State { ST_STARTING, ST_OK, ST_TOO_CLOSE, ST_NO_ECHO, ST_UNSTABLE };

// ======================= ECHO TIMING =======================
volatile int64_t riseUs = 0;
volatile int64_t pulseUs = 0;
volatile bool    echoDone = false;

void IRAM_ATTR echoIsr() {
  int64_t now = esp_timer_get_time();
  if (digitalRead(ECHO_PIN)) riseUs = now;
  else if (riseUs != 0) { pulseUs = now - riseUs; echoDone = true; }
}

// ======================= STATE =======================
WebServer server(80);

float samples[WINDOW];
int   sampleIdx = 0, samplesTaken = 0;
bool  waitingEcho = false;
unsigned long pingSentMs = 0, lastPingMs = 0;

State state = ST_STARTING;
float distanceCm = -1, spreadCm = 0;
int   goodCount = 0, echoCount = 0;

IPAddress controllerIp;
bool haveController = false;
unsigned long lastSendMs = 0, lastLookupMs = 0;
int sendFailures = 0;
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

void sendPing() {
  riseUs = 0; pulseUs = 0; echoDone = false;
  digitalWrite(TRIG_PIN, LOW);  delayMicroseconds(4);
  digitalWrite(TRIG_PIN, HIGH); delayMicroseconds(20);
  digitalWrite(TRIG_PIN, LOW);
  waitingEcho = true; pingSentMs = millis();
}

void storeSample(float v) {
  samples[sampleIdx] = v;
  sampleIdx = (sampleIdx + 1) % WINDOW;
  if (samplesTaken < WINDOW) samplesTaken++;
}

int cmpFloat(const void *a, const void *b) {
  float fa = *(const float *)a, fb = *(const float *)b;
  return (fa > fb) - (fa < fb);
}

void evaluate() {
  if (samplesTaken < WINDOW) return;
  float vals[WINDOW]; int n = 0, closeHits = 0;
  for (int i = 0; i < WINDOW; i++) {
    if (samples[i] == -2) closeHits++;
    else if (!isnan(samples[i])) vals[n++] = samples[i];
  }
  echoCount = n + closeHits;

  if (closeHits > WINDOW / 2) { state = ST_TOO_CLOSE; distanceCm = -1; goodCount = 0; return; }
  if (n < MIN_GOOD) { state = (echoCount < MIN_GOOD) ? ST_NO_ECHO : ST_UNSTABLE; goodCount = n; return; }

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
  goodCount = good;
  if (good < MIN_GOOD) { state = ST_UNSTABLE; return; }

  float avg = sum / good;
  spreadCm = hi - lo;
  if (distanceCm < 0 || fabs(avg - distanceCm) > 10) distanceCm = avg;
  else distanceCm += SMOOTH * (avg - distanceCm);
  state = ST_OK;
}

void serviceSensor() {
  if (waitingEcho) {
    if (echoDone) {
      waitingEcho = false;
      float cm = (pulseUs * speedCmPerUs() / 2.0) * CAL_SCALE + CAL_OFFSET;
      if (cm < BLIND_CM) storeSample(-2);
      else if (cm > MAX_CM) storeSample(NAN);
      else storeSample(cm);
      evaluate();
    } else if (millis() - pingSentMs > ECHO_WAIT_MS) {
      waitingEcho = false; storeSample(NAN); evaluate();
    }
  }
  if (!waitingEcho && millis() - lastPingMs >= PING_GAP_MS) { lastPingMs = millis(); sendPing(); }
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

void buildJson(String &out) {
  JsonDocument d;
  d["state"] = stateName(state);
  d["dist"] = (state == ST_OK) ? distanceCm : -1.0f;
  d["spread"] = spreadCm;
  d["good"] = goodCount;
  d["echoes"] = echoCount;
  d["rssi"] = WiFi.RSSI();
  d["uptimeS"] = millis() / 1000;
  serializeJson(d, out);
}

void sendReading() {
  if (WiFi.status() != WL_CONNECTED) return;
  if (!haveController) {
    if (millis() - lastLookupMs > 10000) findController();
    return;
  }
  // don't send until the first full window is measured
  if (state == ST_STARTING) return;

  String body; buildJson(body);
  HTTPClient http;
  http.setConnectTimeout(1500);
  http.setTimeout(1500);
  String url = "http://" + controllerIp.toString() + "/api/sensor";
  http.begin(url);
  http.addHeader("Content-Type", "application/json");
  int code = http.POST(body);
  http.end();

  if (code == 200) {
    sendFailures = 0; lastSendResult = "ok";
  } else {
    sendFailures++;
    lastSendResult = "failed (" + String(code) + ")";
    if (sendFailures >= 5) {            // controller moved to a new IP? look again
      haveController = false; sendFailures = 0;
      Serial.println("Lost the controller - searching again");
    }
  }
}

// ======================= DEBUG PAGE =======================
void handleApi() {
  String body; buildJson(body);
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.send(200, "application/json", body);
}

void handleRoot() {
  String html = "<!doctype html><meta name=viewport content='width=device-width'>"
                "<meta http-equiv=refresh content=2><body style='font-family:sans-serif;padding:20px'>"
                "<h2>Tank sensor</h2><p style='font-size:48px;margin:0'>";
  html += (state == ST_OK) ? String(distanceCm, 1) + " cm" : String(stateName(state));
  html += "</p><p>Good pings: " + String(goodCount) + "/" + String(WINDOW) +
          "<br>Spread: " + String(spreadCm, 1) + " cm<br>WiFi: " + String(WiFi.RSSI()) + " dBm" +
          "<br>Controller: " + (haveController ? controllerIp.toString() : String("searching")) +
          "<br>Last send: " + lastSendResult + "</p>";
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
  pinMode(TRIG_PIN, OUTPUT); pinMode(ECHO_PIN, INPUT); digitalWrite(TRIG_PIN, LOW);
  for (int i = 0; i < WINDOW; i++) samples[i] = NAN;
  attachInterrupt(digitalPinToInterrupt(ECHO_PIN), echoIsr, CHANGE);

  connectWifi();
  MDNS.begin(HOSTNAME);
  findController();

  server.on("/", handleRoot);
  server.on("/api", handleApi);
  server.begin();
}

void loop() {
  server.handleClient();
  serviceSensor();

  if (millis() - lastSendMs >= SEND_EVERY_MS) {
    lastSendMs = millis();
    sendReading();
    if (state == ST_OK) Serial.printf("Distance %.1f cm (±%.1f)  -> %s\n", distanceCm, spreadCm / 2, lastSendResult.c_str());
    else Serial.printf("%s (%d good) -> %s\n", stateName(state), goodCount, lastSendResult.c_str());
  }

  static unsigned long lastWifi = 0;
  if (millis() - lastWifi > 10000) {
    lastWifi = millis();
    if (WiFi.status() != WL_CONNECTED) { Serial.println("WiFi lost - reconnecting"); WiFi.reconnect(); }
  }
}
