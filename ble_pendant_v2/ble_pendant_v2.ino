#include <ArduinoBLE.h>
#include <PDM.h>
#include <math.h>

// =============================================================================
// AI-Pendant v2 Firmware — Always-On Listening + Adaptive VAD + Pre-Roll + BLE
// Board: Seeed XIAO nRF52840 Sense (Seeeduino:mbed:xiaonRF52840Sense)
// =============================================================================

static const char *SVC_UUID    = "19b10000-e8f2-537e-4f6c-d104768a1214";
static const char *AUDIO_UUID  = "19b10001-e8f2-537e-4f6c-d104768a1214";
static const char *CTRL_UUID   = "19b10002-e8f2-537e-4f6c-d104768a1214";
static const char *STATUS_UUID = "19b10003-e8f2-537e-4f6c-d104768a1214";

static const uint8_t CHANNELS       = 1;
static const int     SAMPLE_RATE    = 16000;
static const int     CHUNK_SAMPLES  = 320;    // 20 ms @ 16 kHz
static const int     ADPCM_BYTES    = 160;    // 4:1 IMA-ADPCM
static const int     HEADER_BYTES   = 5;      // seq(1) + pred(2) + step(1) + flags(1)
static const int     PKT_BYTES      = HEADER_BYTES + ADPCM_BYTES;  // 165 bytes

// Packet flags (pktBuf[4])
static const uint8_t FLAG_SPEECH     = 0x01;
static const uint8_t FLAG_HANGOVER   = 0x02;
static const uint8_t FLAG_BOOKMARK   = 0x04;
static const uint8_t FLAG_CONTINUOUS = 0x08;

// Operating modes
enum Mode : uint8_t {
  MODE_AUTO_VAD   = 'A',  // Default: always listening, streams speech + pre-roll + hangover
  MODE_CONTINUOUS = 'F',  // Streams every 20 ms chunk non-stop (ignores VAD)
  MODE_PAUSED     = 'P',  // Privacy pause (mic off)
};

// Lock-free SPSC ring buffer (power of 2)
static const uint32_t RING_SIZE = 4096;  // 256 ms ISR cushion
static const uint32_t RING_MASK = RING_SIZE - 1;
static int16_t ringBuf[RING_SIZE];
static volatile uint32_t ringHead = 0;
static volatile uint32_t ringTail = 0;

// Pre-roll buffer so the first syllable of speech is never clipped (8 * 20 ms = 160 ms)
static const int PREROLL_CHUNKS = 8;
static int16_t prerollBuf[PREROLL_CHUNKS][CHUNK_SAMPLES];
static int prerollWrite = 0;
static int prerollCount = 0;

static int16_t pdmTmp[256];
static int16_t pcmChunk[CHUNK_SAMPLES];
static uint8_t pktBuf[PKT_BYTES];

// IMA-ADPCM tables
static const int16_t STEP_TABLE[89] = {
  7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
  19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
  50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
  130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
  337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
  876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
  2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
  5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
  15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
};

static const int8_t INDEX_TABLE[16] = {
  -1, -1, -1, -1, 2, 4, 6, 8,
  -1, -1, -1, -1, 2, 4, 6, 8
};

// Encoder state
static int32_t adpcmPred  = 0;
static int8_t  adpcmIndex = 0;
static uint8_t pktSeq     = 0;

// VAD state (1-pole HPF ~100 Hz @ 16 kHz + adaptive noise floor)
static float hpfPrevX = 0.0f;
static float hpfPrevY = 0.0f;
static float noiseFloor = 120.0f;
static int   speechOnCount = 0;
static int   hangoverLeft  = 0;
static const int SPEECH_ON_CHUNKS = 2;    // 40 ms to trigger speech
static const int HANGOVER_CHUNKS  = 75;   // 1.5 s tail after speech drops
static const float MIN_SPEECH_RMS = 420.0f;  // tuned for PDM gain 68

// Paced pre-roll flush state (prevents burst packet drops on VAD transitions)
static int prerollFlushStart = 0;
static int prerollFlushLeft  = 0;
static unsigned long lastPrerollTxMs = 0;
static uint8_t pendingStatusState = 0;

// Runtime state
static Mode mode = MODE_AUTO_VAD;
static bool micRunning = false;
static bool bookmarkPending = false;
static unsigned long bookmarkFlashUntil = 0;
static unsigned long lastHeartbeatMs = 0;
static unsigned long lastLedMs = 0;
static uint8_t heartbeatSeq = 0;

// BLE objects
static BLEService pendantService(SVC_UUID);
static BLECharacteristic audioChar(AUDIO_UUID, BLERead | BLENotify, PKT_BYTES);
static BLEByteCharacteristic ctrlChar(CTRL_UUID, BLEWrite | BLERead);
static BLECharacteristic statusChar(STATUS_UUID, BLERead | BLENotify, 8);

static inline uint8_t adpcmEncode(int16_t sample) {
  int32_t step = STEP_TABLE[adpcmIndex];
  int32_t diff = (int32_t)sample - adpcmPred;
  uint8_t nibble = 0;
  if (diff < 0) {
    nibble = 8;
    diff = -diff;
  }

  int32_t vpdiff = step >> 3;
  if (diff >= step) {
    nibble |= 4;
    diff -= step;
    vpdiff += step;
  }
  step >>= 1;
  if (diff >= step) {
    nibble |= 2;
    diff -= step;
    vpdiff += step;
  }
  step >>= 1;
  if (diff >= step) {
    nibble |= 1;
    vpdiff += step;
  }

  if (nibble & 8) adpcmPred -= vpdiff;
  else            adpcmPred += vpdiff;
  if (adpcmPred > 32767)  adpcmPred = 32767;
  if (adpcmPred < -32768) adpcmPred = -32768;

  adpcmIndex += INDEX_TABLE[nibble];
  if (adpcmIndex < 0)  adpcmIndex = 0;
  if (adpcmIndex > 88) adpcmIndex = 88;
  return nibble;
}

static void setLed(bool r, bool g, bool b) {
  digitalWrite(LED_RED,   r ? LOW : HIGH);
  digitalWrite(LED_GREEN, g ? LOW : HIGH);
  digitalWrite(LED_BLUE,  b ? LOW : HIGH);
}

static void onPDMdata() {
  int avail = PDM.available();
  int maxBytes = (int)sizeof(pdmTmp);
  if (avail > maxBytes) avail = maxBytes;
  int readBytes = PDM.read(pdmTmp, avail);
  int count = readBytes / 2;

  uint32_t head = ringHead;
  uint32_t tail = ringTail;
  for (int i = 0; i < count; i++) {
    uint32_t next = (head + 1) & RING_MASK;
    if (next == tail) break;
    ringBuf[head] = pdmTmp[i];
    head = next;
  }
  ringHead = head;
}

static void sendPacket(const int16_t *samples, uint8_t flags) {
  pktBuf[0] = pktSeq++;
  int16_t predSnap = (int16_t)adpcmPred;
  pktBuf[1] = (uint8_t)(predSnap & 0xFF);
  pktBuf[2] = (uint8_t)((predSnap >> 8) & 0xFF);
  pktBuf[3] = (uint8_t)adpcmIndex;
  pktBuf[4] = flags;

  for (int i = 0; i < ADPCM_BYTES; i++) {
    uint8_t lo = adpcmEncode(samples[i * 2]);
    uint8_t hi = adpcmEncode(samples[i * 2 + 1]);
    pktBuf[HEADER_BYTES + i] = lo | (hi << 4);
  }
  audioChar.writeValue(pktBuf, PKT_BYTES);
}

static void sendStatus(uint8_t stateByte) {
  // [0]=state ('L' listening, 'S' speech, 'C' continuous, 'P' paused)
  // [1]=mode, [2]=hbSeq, [3]=pktSeq, [4..5]=noiseFloor (LE u16), [6..7]=flags/reserved
  uint8_t st[8];
  st[0] = stateByte;
  st[1] = (uint8_t)mode;
  st[2] = heartbeatSeq++;
  st[3] = pktSeq;
  uint16_t nf = (uint16_t)(noiseFloor > 65535.0f ? 65535.0f : noiseFloor);
  st[4] = (uint8_t)(nf & 0xFF);
  st[5] = (uint8_t)((nf >> 8) & 0xFF);
  st[6] = bookmarkPending ? 1 : 0;
  st[7] = 0;
  statusChar.writeValue(st, sizeof(st));
}

static void resetAudioState() {
  ringHead = 0;
  ringTail = 0;
  prerollWrite = 0;
  prerollCount = 0;
  prerollFlushStart = 0;
  prerollFlushLeft = 0;
  pendingStatusState = 0;
  adpcmPred = 0;
  adpcmIndex = 0;
  hpfPrevX = 0.0f;
  hpfPrevY = 0.0f;
  speechOnCount = 0;
  hangoverLeft = 0;
}

static void startMic() {
  if (micRunning) return;
  resetAudioState();
  if (PDM.begin(CHANNELS, SAMPLE_RATE)) {
    micRunning = true;
  } else {
    setLed(true, false, false);
  }
}

static void stopMic() {
  if (!micRunning) return;
  PDM.end();
  micRunning = false;
  resetAudioState();
}

static float computeFilteredRms(int16_t *samples) {
  double sumSq = 0.0;
  for (int i = 0; i < CHUNK_SAMPLES; i++) {
    float x = (float)samples[i];
    // 1-pole high-pass (~100 Hz cutoff @ 16 kHz) removes AC hum, rumble, DC bias
    float y = x - hpfPrevX + 0.96f * hpfPrevY;
    hpfPrevX = x;
    hpfPrevY = y;
    // Write filtered sample back so downstream ASR gets cleaner audio too
    int32_t yi = (int32_t)y;
    if (yi > 32767) yi = 32767;
    if (yi < -32768) yi = -32768;
    samples[i] = (int16_t)yi;
    sumSq += (double)y * (double)y;
  }
  return sqrtf((float)(sumSq / CHUNK_SAMPLES));
}

static void updateLed(bool connected, bool activelySending, unsigned long now) {
  if (now < bookmarkFlashUntil) {
    setLed(true, true, true);  // White flash = bookmark marked
    return;
  }
  if (!connected) {
    // Brief blue blink every 2 s while advertising (saves battery)
    bool blink = ((now - lastLedMs) % 2000UL) < 80UL;
    setLed(false, false, blink);
    return;
  }
  if (mode == MODE_PAUSED) {
    bool blink = ((now - lastLedMs) % 2000UL) < 120UL;
    setLed(blink, false, false);
    return;
  }
  if (activelySending) {
    setLed(false, true, false);  // Solid green = sending speech
  } else {
    // Soft periodic blue pulse = connected & always listening for speech
    bool pulse = ((now - lastLedMs) % 1500UL) < 180UL;
    setLed(false, false, pulse);
  }
}

void setup() {
  pinMode(LED_RED, OUTPUT);
  pinMode(LED_GREEN, OUTPUT);
  pinMode(LED_BLUE, OUTPUT);
  setLed(true, false, false);

  Serial.begin(115200);

  PDM.onReceive(onPDMdata);
  PDM.setBufferSize(sizeof(pdmTmp));
  PDM.setGain(68);  // ~3x louder for far/quiet speakers (e.g. Speaker 2)

  if (!BLE.begin()) {
    setLed(true, false, false);
    while (1) delay(100);
  }

  BLE.setLocalName("AI-Pendant");
  BLE.setDeviceName("AI-Pendant");
  BLE.setAdvertisedService(pendantService);
  BLE.setConnectionInterval(0x0006, 0x000C);  // 7.5 ms - 15 ms

  pendantService.addCharacteristic(audioChar);
  pendantService.addCharacteristic(ctrlChar);
  pendantService.addCharacteristic(statusChar);
  BLE.addService(pendantService);

  ctrlChar.writeValue((uint8_t)mode);
  BLE.advertise();
  lastLedMs = millis();
  setLed(false, false, true);
}

void loop() {
  BLE.poll();
  unsigned long now = millis();

  BLEDevice central = BLE.central();
  if (!central || !central.connected()) {
    if (micRunning) {
      stopMic();
    }
    updateLed(false, false, now);
    delay(10);
    return;
  }

  // Handle control commands from Android / Mac
  if (ctrlChar.written()) {
    uint8_t cmd = ctrlChar.value();
    if (cmd == 'A' || cmd == 'R' || cmd == 1) {
      mode = MODE_AUTO_VAD;
      startMic();
      sendStatus('L');
    } else if (cmd == 'F' || cmd == 2) {
      mode = MODE_CONTINUOUS;
      startMic();
      sendStatus('C');
    } else if (cmd == 'P' || cmd == 'S' || cmd == 0) {
      mode = MODE_PAUSED;
      stopMic();
      sendStatus('P');
    } else if (cmd == 'B') {
      bookmarkPending = true;
      bookmarkFlashUntil = now + 150;
    }
  }

  // True always-on: auto-start listening as soon as a device connects (unless paused)
  if (mode != MODE_PAUSED && !micRunning) {
    startMic();
    lastHeartbeatMs = now;
    sendStatus(mode == MODE_CONTINUOUS ? 'C' : 'L');
  }

  bool activelySending = (mode == MODE_CONTINUOUS) || (hangoverLeft > 0);

  // Pace any pending pre-roll flush: send 1 packet every 12 ms so ArduinoBLE never drops
  if (prerollFlushLeft > 0) {
    if (now - lastPrerollTxMs >= 12UL) {
      lastPrerollTxMs = now;
      sendPacket(prerollBuf[prerollFlushStart], FLAG_SPEECH);
      prerollFlushStart = (prerollFlushStart + 1) % PREROLL_CHUNKS;
      prerollFlushLeft--;
      BLE.poll();
    }
    updateLed(true, true, now);
    return;
  }

  // Send deferred status transition only when not bursting audio
  if (pendingStatusState != 0) {
    sendStatus(pendingStatusState);
    pendingStatusState = 0;
    BLE.poll();
  }

  if (micRunning) {
    while (((ringHead - ringTail) & RING_MASK) >= CHUNK_SAMPLES) {
      uint32_t tail = ringTail;
      for (int i = 0; i < CHUNK_SAMPLES; i++) {
        pcmChunk[i] = ringBuf[tail];
        tail = (tail + 1) & RING_MASK;
      }
      ringTail = tail;

      float rms = computeFilteredRms(pcmChunk);
      uint8_t bm = bookmarkPending ? FLAG_BOOKMARK : 0;

      if (mode == MODE_CONTINUOUS) {
        sendPacket(pcmChunk, FLAG_CONTINUOUS | FLAG_SPEECH | bm);
        bookmarkPending = false;
        activelySending = true;
      } else {
        // Adaptive VAD
        float threshold = noiseFloor * 2.5f;
        if (threshold < MIN_SPEECH_RMS) threshold = MIN_SPEECH_RMS;
        bool isSpeech = (rms > threshold);

        if (isSpeech) {
          speechOnCount++;
          if (speechOnCount >= SPEECH_ON_CHUNKS) {
            if (hangoverLeft == 0) {
              // Schedule paced pre-roll flush instead of bursting 8 packets back-to-back
              prerollFlushStart = (prerollWrite - prerollCount + PREROLL_CHUNKS) % PREROLL_CHUNKS;
              prerollFlushLeft = prerollCount;
              prerollCount = 0;
              lastPrerollTxMs = 0;
              pendingStatusState = 'S';
            }
            hangoverLeft = HANGOVER_CHUNKS;
          }
        } else {
          speechOnCount = 0;
          // Track ambient noise floor slowly when quiet
          if (hangoverLeft == 0) {
            if (rms < noiseFloor) {
              noiseFloor = noiseFloor * 0.90f + rms * 0.10f;
            } else {
              noiseFloor = noiseFloor * 0.995f + rms * 0.005f;
            }
          }
        }

        if (hangoverLeft > 0 || bookmarkPending) {
          uint8_t flags = (isSpeech ? FLAG_SPEECH : FLAG_HANGOVER) | bm;
          if (prerollFlushLeft > 0) {
            // Queue the triggering chunk immediately behind pre-roll without dropping anything
            if (prerollFlushLeft < PREROLL_CHUNKS) {
              memcpy(prerollBuf[prerollWrite], pcmChunk, sizeof(pcmChunk));
              prerollWrite = (prerollWrite + 1) % PREROLL_CHUNKS;
              prerollFlushLeft++;
            }
          } else {
            sendPacket(pcmChunk, flags);
          }
          bookmarkPending = false;
          if (hangoverLeft > 0) hangoverLeft--;
          if (hangoverLeft == 0) pendingStatusState = 'L';
          activelySending = (hangoverLeft > 0);
        } else {
          // Store in pre-roll ring (do not transmit silence over BLE)
          memcpy(prerollBuf[prerollWrite], pcmChunk, sizeof(pcmChunk));
          prerollWrite = (prerollWrite + 1) % PREROLL_CHUNKS;
          if (prerollCount < PREROLL_CHUNKS) prerollCount++;
          activelySending = false;
        }
      }

      BLE.poll();
      // Break out if a pre-roll flush was just queued so it paces immediately
      if (prerollFlushLeft > 0) break;
    }
  }

  // Heartbeat every 5 seconds so Android/Mac confirms pendant is alive
  if (now - lastHeartbeatMs >= 5000UL) {
    lastHeartbeatMs = now;
    uint8_t st = (mode == MODE_PAUSED) ? 'P' : (mode == MODE_CONTINUOUS ? 'C' : (hangoverLeft > 0 ? 'S' : 'L'));
    sendStatus(st);
  }

  updateLed(true, activelySending, now);
}
