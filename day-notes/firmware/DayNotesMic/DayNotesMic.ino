// Day Notes Mic: Seeed XIAO nRF52840 Sense as a wireless microphone for the Day Notes app.
// The mic is off until a phone that paired with the PIN (pin.h) asks for sound. Blue light = streaming.
// Battery: percent (u8), flags (u8: 1 = USB power, 2 = charging). In the Bluetooth advert when idle, and as a 2-byte packet between sound packets.
// When the phone goes out of range while recording, the sound is kept here (saved.h) and sent when it is back:
// first 14 bytes: 1, stretch id (u32), pages (u16), next page (u16), age of its first sample in ms (u32), 0; then its pages, 244 bytes:
// low byte of the id, page (u16), 0, two 120-byte Opus frames of 60 ms.
// Blue light: steady = streaming, short blinks = saving. Advert flags 4 = saving, 8 = saved sound waiting.
// Live packet, 165 bytes: number (u16), ADPCM start value (i16), ADPCM step index (u8), 320 samples as 160 bytes. 16 kHz, 50 a second while someone speaks.
// Silence is not sent live (vad.h). Event packet, 3 bytes: kind (0 = still here, once a second in silence; 1 = bookmark; 2 = older bookmark),
// how long ago (u16), in ms or for kind 2 in seconds.
#include <bluefruit.h>
#include <PDM.h>
#include "pin.h"
#include "saved.h"
#include "vad.h"
#ifndef USB_TEST
#define USB_TEST 0   // 1 = also send raw sound over USB when a computer sends 's'. Test builds only.
#endif
#ifndef MIC_GAIN
#define MIC_GAIN 70  // half-dB steps, 40 = 0 dB, 80 = +20 dB
#endif
#ifndef MARK_PIN
#define MARK_PIN D1  // optional push button between this pin and GND: bookmarks the moment. Nothing connected is fine.
#endif

#define SVC_UUID "c13bc353-7b37-42fc-80cb-75e17b674e79"
#define AUD_UUID "44b33c6f-7ed8-4c7c-bfdd-8081ab402cb9"
BLEService svc(SVC_UUID);
BLECharacteristic audio(AUD_UUID);
BLEDis dis;

const uint32_t RING = 65536;            // 4 s of sound, rides out short radio dropouts
static int16_t ring[RING];
static volatile uint32_t head = 0;      // written by the mic interrupt
static uint32_t tail = 0;               // next sample to send or save
static uint32_t seen = 0;               // next sample to judge
static Vad vad;
static bool want = false, sending = false;
static uint32_t lastSent = 0;
static uint32_t marks[8]; static int marked = 0; static uint32_t flash = 0; // bookmarks the phone does not know of yet
static uint16_t seq = 0;
static bool on = false;
static uint32_t since = 0;              // when the current phone connected
static bool streaming = false;          // a phone was taking sound and has not said goodbye
static bool saving = false;
static volatile bool gone = false, lost = false; // the link ended; lost = it faded instead of being closed

static float hpX = 0, hpY = 0;
void onSound() {
  static int16_t b[256];
  int n = PDM.read(b, min(PDM.available(), (int)sizeof(b))) / 2;
  for (int i = 0; i < n; i++) {         // removes the mic's constant offset and rumble below ~80 Hz
    float x = b[i]; hpY = 0.97f * (hpY + x - hpX); hpX = x;
    ring[head % RING] = (int16_t)constrain(hpY, -32767.0f, 32767.0f); head++;
  }
}

static const int16_t STEP[89] = {7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,20350,22385,24623,27086,29794,32767};
static const int8_t MOVE[8] = {-1,-1,-1,-1,2,4,6,8};
static int pred = 0, idx = 0;
static uint8_t encode(int s) {
  int st = STEP[idx], d = s - pred, c = 0, v = st >> 3;
  if (d < 0) { c = 8; d = -d; }
  if (d >= st) { c |= 4; d -= st; v += st; }
  if (d >= st >> 1) { c |= 2; d -= st >> 1; v += st >> 1; }
  if (d >= st >> 2) { c |= 1; v += st >> 2; }
  pred = constrain(pred + (c & 8 ? -v : v), -32768, 32767);
  idx = constrain(idx + MOVE[c & 7], 0, 88);
  return c;
}

// Battery
#define PIN_CHG 23                      // P0.17, low while the charger is working
static uint8_t batt[2] = {0, 0};
static float mv = 0;
static bool advertised = false;
static uint8_t percent(float v) {       // typical LiPo curve at a light load
  static const uint16_t V[] = {3300, 3500, 3600, 3680, 3730, 3770, 3820, 3870, 3930, 4000, 4080, 4160};
  static const uint8_t  P[] = {   0,    3,    7,   13,   22,   33,   45,   55,   65,   76,   88,  100};
  if (v <= V[0]) return 0;
  for (int i = 1; i < 12; i++) if (v < V[i]) return P[i - 1] + (P[i] - P[i - 1]) * (v - V[i - 1]) / (V[i] - V[i - 1]);
  return 100;
}
static void advertise() {
  uint8_t m[4] = {0xFF, 0xFF, batt[0], batt[1]};   // 0xFFFF = no company
  Bluefruit.Advertising.stop(); Bluefruit.Advertising.clearData();
  Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
  Bluefruit.Advertising.addService(svc);
  Bluefruit.Advertising.addManufacturerData(m, sizeof m);
  Bluefruit.Advertising.start(0);
}
// True when there is something new to tell
static bool battery() {
  static uint32_t last = 0; static bool first = true; static uint8_t was = 0;
  uint32_t r = 0; sd_power_usbregstatus_get(&r);
  bool usb = r & POWER_USBREGSTATUS_VBUSDETECT_Msk, chg = usb && digitalRead(PIN_CHG) == LOW;
  uint8_t f = usb | chg << 1 | saving << 2 | (saved::used && !saving) << 3;
  if (!first && f == was && millis() - last < 5000) return false;
  last = millis();
  float v = analogRead(PIN_VBAT) * 3000.0f / 4096 * 1510 / 510;
  mv = first || (f ^ was) & 3 ? v : mv + (v - mv) * 0.2f;
  was = f;
  uint8_t p = percent(chg ? mv - 20 : mv);          // charging lifts the voltage a little (measured)
  if (chg && p > 99) p = 99;
  if (usb && !chg && mv > 4100) p = 100;
  // Small wobbles do not count, nor does plugging in or out: the number only falls on battery and only rises while charging
  if (!first && (chg ? p < batt[0] : !usb && p > batt[0]) && abs(p - batt[0]) < 8) p = batt[0];
  bool news = first || p != batt[0] || f != batt[1];
  batt[0] = p; batt[1] = f; first = false;
#if !USB_TEST
  if (Serial.dtr() && Serial.availableForWrite() > 60) Serial.printf("battery %d mV %d%% usb=%d charging=%d saved=%d s\n", (int)v, p, usb, chg, saved::used * 120 / 1000);
#endif
  return news;
}

// Only a link that was paired with the PIN counts
static bool trusted(uint16_t h) {
  BLEConnection* c = Bluefruit.Connection(h);
  return c && c->connected() && c->secured() && c->getSecureMode().lv >= 3;
}

void connected(uint16_t h) {
  since = millis();
  BLEConnection* c = Bluefruit.Connection(h);
  c->requestPHY(BLE_GAP_PHY_2MBPS); c->requestDataLengthUpdate();
}

void disconnected(uint16_t, uint8_t why) {
  lost = why == BLE_HCI_CONNECTION_TIMEOUT || why == BLE_HCI_STATUS_CODE_LMP_RESPONSE_TIMEOUT || why == BLE_HCI_CONN_TERMINATED_DUE_TO_MIC_FAILURE;
  gone = true;
}

// Judges afresh from the next sample to send. Starts by sending, so the phone hears something at once.
static void listen() { seen = tail; vad.reset(); want = sending = false; }

static void mic(bool run) {
  if (run == on) return;
  on = run;
  if (run) { head = tail = 0; listen(); lastSent = millis(); hpX = hpY = 0; pred = idx = 0; PDM.begin(1, 16000); PDM.setGain(MIC_GAIN); }
  else PDM.end();
}

static void work(void*);

void setup() {
  Serial.begin(115200);
  const int leds[] = {LED_RED, LED_GREEN, LED_BLUE}; for (int l : leds) { pinMode(l, OUTPUT); digitalWrite(l, HIGH); }
  digitalWrite(VBAT_ENABLE, LOW);       // stays low: high while charging can damage the measuring pin
  pinMode(PIN_CHG, INPUT_PULLUP); pinMode(MARK_PIN, INPUT_PULLUP);
  analogReference(AR_INTERNAL_3_0); analogReadResolution(12); analogSampleTime(40); analogOversampling(16);
  delay(5); battery();
  PDM.onReceive(onSound); PDM.setBufferSize(512);
  Bluefruit.configPrphConn(247, 12, 8, BLE_GATTC_WRITE_CMD_TX_QUEUE_SIZE_DEFAULT);
  Bluefruit.begin(1, 0);
  Bluefruit.autoConnLed(false);
  Bluefruit.setTxPower(8);
  Bluefruit.setName("Day Notes Mic");
  Bluefruit.Security.setPIN(MIC_PIN);
  Bluefruit.Periph.setConnectCallback(connected); Bluefruit.Periph.setDisconnectCallback(disconnected);
  dis.setModel("XIAO nRF52840 Sense"); dis.setFirmwareRev("1.3"); dis.begin();
  svc.begin();
  audio.setProperties(CHR_PROPS_NOTIFY);
  audio.setPermission(SECMODE_ENC_WITH_MITM, SECMODE_NO_ACCESS);
  audio.setMaxLen(244);
  audio.begin();
  Bluefruit.ScanResponse.addName();
  Bluefruit.Advertising.restartOnDisconnect(true);
  Bluefruit.Advertising.setInterval(160, 800); // 100 ms, then 500 ms
  Bluefruit.Advertising.setFastTimeout(60);
  advertise();
  xTaskCreate(work, "work", 8192, NULL, TASK_PRIO_LOW, NULL); // 32 KB
}

static bool told = false;               // this phone knows which stretch is coming

// Sends the next saved page. True when there was something to do.
static bool handOver(uint16_t h) {
  static uint32_t doneAt = 0; static int cur = -1;
  if (!saved::used || saved::open || Bluefruit.Connection(h)->getMtu() < 247) return false;
  int i = saved::at();
  if (i < 0) {                          // all sent; if the link holds, it arrived
    if (!doneAt) doneAt = millis();
    if (millis() - doneAt > 3000) { saved::forget(); doneAt = 0; cur = -1; }
    return false;
  }
  doneAt = 0;
  const saved::Stretch& s = saved::list[i]; uint16_t page = saved::out - s.first;
  if (!told || cur != i) {
    uint32_t age = millis() - s.start; uint8_t m[14] = {1}; memcpy(m + 1, &s.id, 4); memcpy(m + 5, &s.count, 2); memcpy(m + 7, &page, 2); memcpy(m + 9, &age, 4);
    if (audio.notify(h, m, sizeof m)) { told = true; cur = i; }
    return true;
  }
  uint8_t p[244] = {(uint8_t)s.id, (uint8_t)page, (uint8_t)(page >> 8), 0};
  if (!saved::get(saved::out, p + 4)) { saved::out++; return true; }
  if (audio.notify(h, p, sizeof p)) saved::out++;
  return true;
}

static void savePage() {
  static int16_t b[saved::SAMPLES];
  for (int i = 0; i < saved::SAMPLES; i++) b[i] = ring[(tail + i) % RING];
  if (saved::put(b)) tail += saved::SAMPLES; else { saved::stop(); saving = false; listen(); }
}

static bool event(uint16_t h, uint8_t kind, uint32_t ago) {
  uint16_t a = min(ago, (uint32_t)65535); uint8_t p[3] = {kind, (uint8_t)a, (uint8_t)(a >> 8)};
  if (!audio.notify(h, p, sizeof p)) return false;
  lastSent = millis(); return true;
}

// Notes a press while the mic is on, with a short green flash. Out of range it waits here like the sound does.
static void button() {
  static bool was = false; static uint32_t changed = 0;
  bool down = digitalRead(MARK_PIN) == LOW; uint32_t t = millis();
  if (down != was && t - changed > 50) { was = down; changed = t; if (down && on && marked < 8) { marks[marked++] = t; flash = t; } }
  digitalWrite(LED_GREEN, on && flash && t - flash < 150 ? LOW : HIGH);
}

// Judges everything heard so far
static void judge() {
  while (head - seen >= Vad::FRAME) {
    float e = 0; for (int i = 0; i < Vad::FRAME; i++) { float x = ring[(seen + i) % RING]; e += x * x; }
    e = sqrtf(e / Vad::FRAME);
    want = vad.feed(e) || e < 0.5f;     // no noise at all is a broken mic: the app notices that by itself, if it gets to hear it
    seen += Vad::FRAME;
    if (want) sending = true;
    else if (!sending && seen - tail > Vad::PREROLL * Vad::FRAME) tail = seen - Vad::PREROLL * Vad::FRAME; // only the pre-roll waits
  }
}

static void step() {
  uint16_t h = Bluefruit.connHandle();
  bool link = h != BLE_CONN_HANDLE_INVALID && Bluefruit.connected();
  bool phone = link && trusted(h) && audio.notifyEnabled(h) && Bluefruit.Connection(h)->getMtu() >= 168;
  // Strangers may not sit on the only connection
  if (link && !trusted(h) && millis() - since > 60000) { Bluefruit.disconnect(h); since = millis(); }
  if (gone) {
    gone = false; told = false; saved::back(10);
    if (streaming && lost && on) saving = true;
    streaming = false;
  } else if (streaming && link && !phone) streaming = false; // the phone stopped listening
  if (phone) streaming = true;
  bool usb = false;
#if USB_TEST
  static bool ask = false, pretend = false;
  while (Serial.available()) {
    int c = Serial.read(); if (c == 's') ask = true; if (c == 'x') ask = false;
    if (c == 'b') { pretend = saving = true; saved::slowest = 0; }   // as if a phone had just gone
    if (c == 'e') { pretend = saving = false; saved::stop(); listen(); }
    if (c == 'f') saved::forget();
    if (c == 'F') {                     // fills the whole memory with a made-up sound, no mic
      static int16_t b[saved::SAMPLES]; float ph = 0; uint32_t t = millis(), x = 1; saved::forget(); saved::slowest = 0; saved::start(millis());
      while (true) {
        for (int i = 0; i < saved::SAMPLES; i++) { x = x * 1664525 + 1013904223; float f = 120 + 60 * sinf((saved::used * 1920.0f + i) / 9000); ph += f / 16000; if (ph > 1) ph -= 1; b[i] = (ph < 0.2f ? 6000 : -1500) + (int)(x >> 21) - 1024; }
        if (!saved::put(b)) break;
        if (saved::used % 1024 == 0) Serial.printf("filled %d pages, %lu ms a page, slowest %lu\n", saved::used, (millis() - t) / saved::used, saved::slowest);
        delay(1);
      }
      saved::stop(); Serial.printf("full: %d pages = %d s, why=%d stack=%lu\n", saved::used, saved::used * 120 / 1000, saved::why, (unsigned long)uxTaskGetStackHighWaterMark(NULL) * 4);
    }
    if (c == 'w' && !saved::used) { int bad = 0; saved::tries = saved::wakes = 0; for (int i = 0; i < 200; i++) { saved::wake(); if (!saved::awake) bad++; delay(i % 7); saved::rest(); delay(i % 11); } Serial.printf("wake: 200 rounds, %d failed, %lu tries\n", bad, saved::tries); }
    if (c == '?') Serial.printf("phone=%d ready=%d saving=%d pages=%d stretches=%d slowest=%lu ms behind=%lu ms stack=%lu heap=%d why=%d\n", phone, saved::ready, saving, saved::used, saved::n, saved::slowest, on ? (head - tail) / 16 : 0, (unsigned long)uxTaskGetStackHighWaterMark(NULL) * 4, dbgHeapFree(), saved::why);
    if (c == 'd') { uint8_t b[240]; for (uint16_t i = 0; i < saved::used; i++) if (saved::get(i, b)) { int o = 0; while (o < 240) o += Serial.write(b + o, 240 - o); } Serial.flush(); }
  }
  if (!Serial.dtr()) ask = false;
  usb = ask && !phone;
#endif
  static bool tell = false; static uint32_t toldAt = 0;
  if (battery()) { tell = true; advertised = false; }
  if (!link && !advertised) { advertise(); advertised = true; }
  mic(phone || usb || saving || (streaming && !link));       // the last one: the reason for the lost link is about to arrive
  digitalWrite(LED_BLUE, on && (saving ? millis() % 3000 < 40 : phone || usb) ? LOW : HIGH);
  button();
  if (!on) { delay(50); return; }

  // The phone has not taken anything for 2.5 s: it is probably leaving, so start saving before the ring is full
  if (phone && !saving && head - tail > 40000 && saved::room()) saving = true;
  if (saving) {
    static uint32_t tried = 0;
    if (phone && millis() - tried > 1000) { tried = millis(); if (audio.notify(h, batt, sizeof batt)) { saved::stop(); saving = false; listen(); return; } }
    if (!saved::open && !saved::start(millis() - (head - tail) / 16)) { saving = false; listen(); return; }
    if (head - tail >= saved::SAMPLES) savePage(); else delay(10);
    return;
  }
  if (phone && (tell || millis() - toldAt > 10000) && audio.notify(h, batt, sizeof batt)) { tell = false; toldAt = millis(); }
  if (head - tail > RING - 2048) { uint32_t skip = (head - tail - 8000) / 320; tail += skip * 320; seq += skip; if ((int32_t)(seen - tail) < 0) seen = tail; } // far behind: drop the oldest
  if (usb) {
    if (head - tail < 320) { delay(4); return; }
    int16_t b[320]; for (int i = 0; i < 320; i++) b[i] = ring[(tail + i) % RING];
    Serial.write((uint8_t*)b, sizeof b); tail += 320; seen = tail; return;
  }
  if (!phone) { delay(4); return; }
  judge();
  if (marked) { uint32_t ago = millis() - marks[0]; if (ago < 60000 ? event(h, 1, ago) : event(h, 2, ago / 1000)) { marked--; memmove(marks, marks + 1, marked * sizeof marks[0]); } }
  if (sending && tail == seen && !want) sending = false; // all of it is out
  if (!sending || tail == seen) {       // nothing live to send, so there is time for saved sound
    if (millis() - lastSent > 1000) event(h, 0, 0);
    if (!handOver(h)) delay(4);
    return;
  }
  int pred0 = pred, idx0 = idx;
  uint8_t p[165]; p[0] = seq; p[1] = seq >> 8; p[2] = pred; p[3] = pred >> 8; p[4] = idx;
  for (int i = 0; i < 160; i++) { uint8_t a = encode(ring[(tail + 2 * i) % RING]); p[5 + i] = a | encode(ring[(tail + 2 * i + 1) % RING]) << 4; }
  if (audio.notify(h, p, sizeof p)) { tail += 320; seq++; lastSent = millis(); } else { pred = pred0; idx = idx0; }
}

// Opus needs far more stack than the usual loop has
static void work(void*) { saved::begin(); for (;;) step(); }
void loop() { delay(60000); }
