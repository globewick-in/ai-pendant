// Decides which 20 ms frames are worth sending. Based on ble_pendant_v2 (same pre-roll, start and hangover), except for how it
// judges loudness: a fixed minimum missed quiet people completely, so the limit follows the quietest moments of the last 8 seconds.
// When in doubt it sends. Plain C++, so it can be tested on a computer (../test).
#pragma once
#include <math.h>
#include <stdint.h>

struct Vad {
  static const int FRAME = 320;     // 20 ms at 16 kHz
  static const int PREROLL = 8;     // 160 ms from before speech was noticed, so first syllables are whole
  static const int START = 2;       // loud frames in a row that count as speech, so a click is not enough
  static const int HANGOVER = 75;   // keep sending 1.5 s after the last speech
  static const int BLOCK = 50, BLOCKS = 8;
  static constexpr float LOWEST = 80, HIGHEST = 500; // the limit stays between these; in a very loud room everything is sent

  float low[BLOCKS], now; int block, n, loud, left;
  Vad() { reset(); }
  // A new connection starts by sending, so the phone hears something at once
  void reset() { for (float& x : low) x = 1e9f; now = 1e9f; block = n = loud = 0; left = HANGOVER; }

  float limit() const {
    float m = now; for (float x : low) m = fminf(m, x);
    return fminf(fmaxf(m * 1.5f, LOWEST), HIGHEST);
  }
  // Takes the loudness (RMS) of the next frame. True while sound should be sent.
  bool feed(float rms) {
    now = fminf(now, rms);
    if (++n == BLOCK) { low[block] = now; block = (block + 1) % BLOCKS; now = 1e9f; n = 0; }
    if (rms > limit()) { if (++loud >= START) left = HANGOVER + 1; } else loud = 0;
    if (left > 0) left--;
    return left > 0;
  }
};
