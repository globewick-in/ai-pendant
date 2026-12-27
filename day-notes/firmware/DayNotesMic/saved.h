// Keeps sound in the board's own 2 MB memory while the phone is out of range, and hands it over when the phone is back.
// Opus, 16 kbit/s: every 256-byte page holds 240 bytes = two 60 ms frames = 120 ms, so 8192 pages are 16.4 minutes.
// Encrypted with a key that exists only in RAM. Forgetting the key deletes everything, and so does losing power.
#pragma once
#include <Adafruit_SPIFlash.h>
#include <opus.h>

namespace saved {
const uint16_t PAGES = 8192, BYTES = 240, SAMPLES = 1920; // sound in one page
const int MOST = 12;                    // separate absences that fit before the phone has fetched them
struct Stretch { uint32_t id, start; uint16_t first, count; };
static Stretch list[MOST]; static int n = 0;
static uint16_t used = 0, out = 0;      // pages written, pages handed over
static bool open = false, ready = false, awake = false;
static uint8_t key[16];
static OpusEncoder* enc = nullptr;
static int why = 0;                     // what went wrong last, for tests
static uint32_t slowest = 0;            // ms for one page, for tests

static Adafruit_FlashTransport_QSPI bus;
static Adafruit_SPIFlashBase chip(&bus);
static const SPIFlash_Device_t PART = { // Puya P25Q16H, 2 MB
  .total_size = 1UL << 21, .start_up_time_us = 10000, .manufacturer_id = 0x85, .memory_type = 0x60, .capacity = 0x15,
  .max_clock_speed_mhz = 55, .quad_enable_bit_mask = 0x02, .has_sector_protection = true, .supports_fast_read = true,
  .supports_qspi = true, .supports_qspi_writes = true, .write_status_register_split = true, .single_status_byte = false, .is_fram = false };

// The driver only talks to a memory that is awake, so the wake-up command (0xAB) is sent by hand
static void knock() {
  const int hi[] = {PIN_QSPI_CS, PIN_QSPI_IO2, PIN_QSPI_IO3}, lo[] = {PIN_QSPI_SCK, PIN_QSPI_IO0};
  for (int p : hi) { digitalWrite(p, HIGH); pinMode(p, OUTPUT); digitalWrite(p, HIGH); }
  for (int p : lo) { pinMode(p, OUTPUT); digitalWrite(p, LOW); }
  digitalWrite(PIN_QSPI_CS, LOW);
  for (int i = 7; i >= 0; i--) { digitalWrite(PIN_QSPI_IO0, 0xAB >> i & 1); digitalWrite(PIN_QSPI_SCK, HIGH); digitalWrite(PIN_QSPI_SCK, LOW); }
  digitalWrite(PIN_QSPI_CS, HIGH); delay(1);
}
static uint32_t tries = 0, wakes = 0;    // for tests
static void wake() {
  for (int i = 0; !awake && i < 6; i++) {
    tries++; if (i) { bus.end(); delay(i * 5); }
    knock(); bus.begin(); awake = chip.begin(&PART, 1);
  }
  wakes++;
}
static void rest() { if (!awake) return; chip.waitUntilReady(); bus.runCommand(0xB9); delay(1); bus.end(); pinMode(PIN_QSPI_CS, OUTPUT); digitalWrite(PIN_QSPI_CS, HIGH); awake = false; }

static void random(uint8_t* p, int len) { while (len) { int k = min(len, 4); if (sd_rand_application_vector_get(p, k) == NRF_SUCCESS) { p += k; len -= k; } else delay(5); } }
static void forget() { random(key, sizeof key); n = 0; used = out = 0; open = false; rest(); }

// AES counter mode. A page number is used once per key.
static void crypt(uint16_t page, uint8_t* b) {
  nrf_ecb_hal_data_t e; memcpy(e.key, key, 16); memset(e.cleartext, 0, 16);
  e.cleartext[0] = page; e.cleartext[1] = page >> 8;
  for (int i = 0; i < BYTES / 16; i++) {
    e.cleartext[2] = i;
    while (sd_ecb_block_encrypt(&e) != NRF_SUCCESS) delay(1);
    for (int k = 0; k < 16; k++) b[i * 16 + k] ^= e.ciphertext[k];
  }
}

// After Bluetooth is on
static void begin() {
  int size = opus_encoder_get_size(1); enc = (OpusEncoder*)malloc(size);
  ready = enc && opus_encoder_init(enc, 16000, 1, OPUS_APPLICATION_VOIP) == OPUS_OK;
  if (ready) {
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(16000)); opus_encoder_ctl(enc, OPUS_SET_VBR(0)); opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(2));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    opus_encoder_ctl(enc, OPUS_SET_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
    wake(); ready = awake;
  }
  forget();
}

static bool room() { return ready && used < PAGES && (open || n < MOST); }
static bool start(uint32_t since) {     // since = millis() of the first sample
  if (open) return true;
  if (!room()) return false;
  wake(); if (!awake) return false;
  Stretch& s = list[n++]; random((uint8_t*)&s.id, 4); s.start = since; s.first = used; s.count = 0;
  opus_encoder_ctl(enc, OPUS_RESET_STATE);
  return open = true;
}
static void stop() { if (!open) return; open = false; if (!list[n - 1].count) n--; }

// Takes SAMPLES samples. False when the memory is full or fails.
static bool put(const int16_t* pcm) {
  if (!open || used >= PAGES) return false;
  uint32_t t = millis(); uint8_t b[BYTES];
  for (int k = 0; k < 2; k++) {
    int len = opus_encode(enc, pcm + k * SAMPLES / 2, SAMPLES / 2, b + k * BYTES / 2, BYTES / 2);
    if (len <= 0) { why = len; return false; }
    if (len < BYTES / 2 && opus_packet_pad(b + k * BYTES / 2, len, BYTES / 2) != OPUS_OK) { why = -100; return false; }
  }
  crypt(used, b);
  if (used % 16 == 0 && !chip.eraseSector(used / 16)) { why = -101; return false; }
  if (chip.writeBuffer((uint32_t)used * 256, b, BYTES) != BYTES) { why = -102; return false; }
  used++; list[n - 1].count++;
  slowest = max(slowest, millis() - t);
  return true;
}

static int at() { for (int i = 0; i < n; i++) if (out < list[i].first + list[i].count) return i; return -1; } // the stretch being handed over
static bool get(uint16_t page, uint8_t* b) { wake(); if (chip.readBuffer((uint32_t)page * 256, b, BYTES) != BYTES) return false; crypt(page, b); return true; }
static void back(int k) { out = out > k ? out - k : 0; }  // the link broke: the last few may not have arrived
}
