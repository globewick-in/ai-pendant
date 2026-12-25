// Day Notes Mic: Seeed XIAO nRF52840 Sense as a wireless microphone for the Day Notes app.
// The mic is off until a phone that paired with the PIN (pin.h) asks for sound. Blue light = streaming.
// Packet: number (u16), ADPCM start value (i16), ADPCM step index (u8), 320 samples as 160 bytes. 16 kHz, 50 packets a second.
#include <bluefruit.h>
#include <PDM.h>
#include "pin.h"
#ifndef USB_TEST
#define USB_TEST 0   // 1 = also send raw sound over USB when a computer sends 's'. Test builds only.
#endif
#ifndef MIC_GAIN
#define MIC_GAIN 70  // half-dB steps, 40 = 0 dB, 80 = +20 dB
#endif

#define SVC_UUID "c13bc353-7b37-42fc-80cb-75e17b674e79"
#define AUD_UUID "44b33c6f-7ed8-4c7c-bfdd-8081ab402cb9"
BLEService svc(SVC_UUID);
BLECharacteristic audio(AUD_UUID);
BLEDis dis;

const uint32_t RING = 65536;            // 4 s of sound, rides out short radio dropouts
static int16_t ring[RING];
static volatile uint32_t head = 0;      // written by the mic interrupt
static uint32_t tail = 0;
static uint16_t seq = 0;
static bool on = false;
static uint32_t since = 0;              // when the current phone connected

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

static void mic(bool want) {
  if (want == on) return;
  on = want;
  if (want) { head = tail = 0; hpX = hpY = 0; pred = idx = 0; PDM.begin(1, 16000); PDM.setGain(MIC_GAIN); }
  else PDM.end();
  digitalWrite(LED_BLUE, want ? LOW : HIGH);
}

void setup() {
  Serial.begin(115200);
  const int leds[] = {LED_RED, LED_GREEN, LED_BLUE}; for (int l : leds) { pinMode(l, OUTPUT); digitalWrite(l, HIGH); }
  PDM.onReceive(onSound); PDM.setBufferSize(512);
  Bluefruit.configPrphConn(247, 12, 8, BLE_GATTC_WRITE_CMD_TX_QUEUE_SIZE_DEFAULT);
  Bluefruit.begin(1, 0);
  Bluefruit.autoConnLed(false);
  Bluefruit.setTxPower(8);
  Bluefruit.setName("Day Notes Mic");
  Bluefruit.Security.setPIN(MIC_PIN);
  Bluefruit.Periph.setConnectCallback(connected);
  dis.setModel("XIAO nRF52840 Sense"); dis.setFirmwareRev("1.0"); dis.begin();
  svc.begin();
  audio.setProperties(CHR_PROPS_NOTIFY);
  audio.setPermission(SECMODE_ENC_WITH_MITM, SECMODE_NO_ACCESS);
  audio.setMaxLen(165);
  audio.begin();
  Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
  Bluefruit.Advertising.addService(svc);
  Bluefruit.ScanResponse.addName();
  Bluefruit.Advertising.restartOnDisconnect(true);
  Bluefruit.Advertising.setInterval(160, 800); // 100 ms, then 500 ms
  Bluefruit.Advertising.setFastTimeout(60);
  Bluefruit.Advertising.start(0);
}

void loop() {
  uint16_t h = Bluefruit.connHandle();
  bool link = h != BLE_CONN_HANDLE_INVALID && Bluefruit.connected();
  bool phone = link && trusted(h) && audio.notifyEnabled(h) && Bluefruit.Connection(h)->getMtu() >= 168;
  // Strangers may not sit on the only connection
  if (link && !trusted(h) && millis() - since > 60000) { Bluefruit.disconnect(h); since = millis(); }
  bool usb = false;
#if USB_TEST
  static bool ask = false; static uint32_t rate = 0;
  while (Serial.available()) { int c = Serial.read(); if (c == 's') ask = true; if (c == 'x') ask = false; }
  if (!Serial.dtr()) ask = false;
  usb = ask && !phone;
#endif
  mic(phone || usb);
  if (!on) { delay(50); return; }
  if (head - tail < 320) { delay(4); return; }
  if (head - tail > RING - 2048) { uint32_t skip = (head - tail - 8000) / 320; tail += skip * 320; seq += skip; } // far behind: drop the oldest
  if (usb) {
    int16_t b[320]; for (int i = 0; i < 320; i++) b[i] = ring[(tail + i) % RING];
    Serial.write((uint8_t*)b, sizeof b); tail += 320; return;
  }
  uint8_t p[165]; p[0] = seq; p[1] = seq >> 8; p[2] = pred; p[3] = pred >> 8; p[4] = idx;
  for (int i = 0; i < 160; i++) { uint8_t a = encode(ring[tail++ % RING]); p[5 + i] = a | encode(ring[tail++ % RING]) << 4; }
  seq++;
  while (!audio.notify(h, p, sizeof p)) { if (!trusted(h) || !audio.notifyEnabled(h)) return; delay(5); }
}
