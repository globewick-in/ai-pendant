#include <ArduinoBLE.h>
#include <PDM.h>

// BLE UUIDs (custom service for AI Pendant)
static const char *SVC_UUID   = "19b10000-e8f2-537e-4f6c-d104768a1214";
static const char *AUDIO_UUID = "19b10001-e8f2-537e-4f6c-d104768a1214";
static const char *CTRL_UUID  = "19b10002-e8f2-537e-4f6c-d104768a1214";

static const uint8_t CHANNELS = 1;
static const int SAMPLE_RATE = 16000;
static const int CHUNK_SAMPLES = 320;    // 20 ms @ 16 kHz
static const int ADPCM_BYTES = 160;      // 320 nibbles = 160 bytes (4:1)
static const int HEADER_BYTES = 5;       // seq(1) + pred(2) + stepIdx(1) + flags(1)
static const int PKT_BYTES = HEADER_BYTES + ADPCM_BYTES;  // 165 bytes

// Lock-free SPSC ring buffer (power of 2)
static const uint32_t RING_SIZE = 4096;  // 256 ms cushion
static const uint32_t RING_MASK = RING_SIZE - 1;
static int16_t ringBuf[RING_SIZE];
static volatile uint32_t ringHead = 0;
static volatile uint32_t ringTail = 0;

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

static int32_t adpcmPred = 0;
static int8_t adpcmIndex = 0;
static uint8_t pktSeq = 0;
static volatile bool streaming = false;

static BLEService pendantService(SVC_UUID);
static BLECharacteristic audioChar(AUDIO_UUID, BLERead | BLENotify, PKT_BYTES);
static BLEByteCharacteristic ctrlChar(CTRL_UUID, BLEWrite | BLERead);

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

  if (nibble & 8) {
    adpcmPred -= vpdiff;
  } else {
    adpcmPred += vpdiff;
  }
  if (adpcmPred > 32767) adpcmPred = 32767;
  if (adpcmPred < -32768) adpcmPred = -32768;

  adpcmIndex += INDEX_TABLE[nibble];
  if (adpcmIndex < 0) adpcmIndex = 0;
  if (adpcmIndex > 88) adpcmIndex = 88;
  return nibble;
}

static void setLed(bool r, bool g, bool b) {
  // Active LOW RGB LED on XIAO nRF52840
  digitalWrite(LED_RED, r ? LOW : HIGH);
  digitalWrite(LED_GREEN, g ? LOW : HIGH);
  digitalWrite(LED_BLUE, b ? LOW : HIGH);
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
    if (next == tail) break;  // drop on overflow rather than corrupting
    ringBuf[head] = pdmTmp[i];
    head = next;
  }
  ringHead = head;
}

static void startStream() {
  if (streaming) return;
  ringHead = 0;
  ringTail = 0;
  adpcmPred = 0;
  adpcmIndex = 0;
  pktSeq = 0;
  if (PDM.begin(CHANNELS, SAMPLE_RATE)) {
    streaming = true;
    setLed(false, true, false);  // Green = streaming
  } else {
    setLed(true, false, false);  // Red = PDM error
  }
}

static void stopStream() {
  if (!streaming) return;
  PDM.end();
  streaming = false;
  ringHead = 0;
  ringTail = 0;
  setLed(false, false, true);  // Blue = connected & idle
}

void setup() {
  pinMode(LED_RED, OUTPUT);
  pinMode(LED_GREEN, OUTPUT);
  pinMode(LED_BLUE, OUTPUT);
  setLed(true, false, false);

  Serial.begin(115200);

  PDM.onReceive(onPDMdata);
  PDM.setBufferSize(sizeof(pdmTmp));
  PDM.setGain(40);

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
  BLE.addService(pendantService);

  ctrlChar.writeValue((uint8_t)'S');
  BLE.advertise();

  setLed(false, false, true);  // Blue = advertising
}

void loop() {
  BLE.poll();

  BLEDevice central = BLE.central();
  if (!central || !central.connected()) {
    if (streaming) {
      PDM.end();
      streaming = false;
      ringHead = 0;
      ringTail = 0;
    }
    setLed(false, false, true);  // Blue = waiting/advertising
    delay(5);
    return;
  }

  if (!streaming) {
    setLed(false, false, true);
  }

  if (ctrlChar.written()) {
    uint8_t cmd = ctrlChar.value();
    if (cmd == 'R' || cmd == 1) {
      startStream();
    } else if (cmd == 'S' || cmd == 0) {
      stopStream();
    }
  }

  if (!streaming) return;

  // Send all ready 20 ms chunks
  while (((ringHead - ringTail) & RING_MASK) >= CHUNK_SAMPLES) {
    uint32_t tail = ringTail;
    for (int i = 0; i < CHUNK_SAMPLES; i++) {
      pcmChunk[i] = ringBuf[tail];
      tail = (tail + 1) & RING_MASK;
    }
    ringTail = tail;

    // Header: predictor state BEFORE encoding this chunk (self-syncing per packet)
    pktBuf[0] = pktSeq++;
    int16_t predSnapshot = (int16_t)adpcmPred;
    pktBuf[1] = (uint8_t)(predSnapshot & 0xFF);
    pktBuf[2] = (uint8_t)((predSnapshot >> 8) & 0xFF);
    pktBuf[3] = (uint8_t)adpcmIndex;
    pktBuf[4] = 0;

    for (int i = 0; i < ADPCM_BYTES; i++) {
      uint8_t lo = adpcmEncode(pcmChunk[i * 2]);
      uint8_t hi = adpcmEncode(pcmChunk[i * 2 + 1]);
      pktBuf[HEADER_BYTES + i] = lo | (hi << 4);
    }

    audioChar.writeValue(pktBuf, PKT_BYTES);
    BLE.poll();
  }
}
