#include <PDM.h>

static const uint8_t CHANNELS = 1;
static const int SAMPLE_RATE = 16000;
static const int PDM_BUFFER_SAMPLES = 512;

short sampleBuffer[PDM_BUFFER_SAMPLES];
volatile int samplesRead = 0;
bool recording = false;

void onPDMdata() {
  int bytesAvailable = PDM.available();
  if (bytesAvailable > (int)sizeof(sampleBuffer)) {
    bytesAvailable = sizeof(sampleBuffer);
  }
  PDM.read(sampleBuffer, bytesAvailable);
  samplesRead = bytesAvailable / (int)sizeof(short);
}

void setLed(bool on) {
  // XIAO nRF52840 RGB LEDs are active LOW
  digitalWrite(LED_GREEN, on ? LOW : HIGH);
}

void setup() {
  pinMode(LED_GREEN, OUTPUT);
  setLed(false);

  Serial.begin(921600);
  // Don't block forever if powered without serial monitor
  unsigned long t0 = millis();
  while (!Serial && (millis() - t0 < 2000)) {
    delay(10);
  }

  PDM.onReceive(onPDMdata);
  PDM.setBufferSize(sizeof(sampleBuffer));
  PDM.setGain(40);
}

void loop() {
  while (Serial.available() > 0) {
    char cmd = (char)Serial.read();
    if (cmd == 'R' && !recording) {
      samplesRead = 0;
      if (PDM.begin(CHANNELS, SAMPLE_RATE)) {
        recording = true;
        setLed(true);
        Serial.write((const uint8_t *)"SYNC", 4);
      } else {
        Serial.write((const uint8_t *)"ERR!", 4);
      }
    } else if (cmd == 'S' && recording) {
      PDM.end();
      recording = false;
      samplesRead = 0;
      setLed(false);
    } else if (cmd == 'P') {
      Serial.write((const uint8_t *)"PONG", 4);
    }
  }

  if (recording && samplesRead > 0) {
    int count = samplesRead;
    samplesRead = 0;
    Serial.write((const uint8_t *)sampleBuffer, count * sizeof(short));
  }
}
