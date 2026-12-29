// Tests the mic's speech detector on a computer, with a 16 kHz mono 16-bit WAV of speech:
//   c++ -O2 vad_test.cpp -o vad_test && ./vad_test speech.wav [loudness factor] [room noise RMS]
// Puts 20 s of room noise before and after the speech. Prints how much of the noise is sent and how much of the clearly
// spoken part (frames within 20 dB of the loudest, and above the noise) is missed.
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>
#ifndef VAD_H
#define VAD_H "../DayNotesMic/vad.h"
#endif
#include VAD_H
int main(int n, char** a) {
  FILE* f = n > 1 ? fopen(a[1], "rb") : nullptr; if (!f) { puts("which file?"); return 1; }
  float k = n > 2 ? atof(a[2]) : 1, room = n > 3 ? atof(a[3]) : 50; fseek(f, 44, SEEK_SET);
  std::vector<float> s(320000); int16_t v; while (fread(&v, 2, 1, f) == 1) s.push_back(v * k);
  size_t from = 1000, to = s.size() / 320; s.resize(to * 320 + 320000);
  std::mt19937 g(1); std::normal_distribution<float> d(0, room);
  std::vector<float> r, pure; float hx = 0, hy = 0, px = 0, py = 0;
  for (size_t i = 0; i + 320 <= s.size(); i += 320) {
    double e = 0, q = 0;
    for (int j = 0; j < 320; j++) { float x = s[i + j], y = x + d(g); py = 0.97f * (py + x - px); px = x; hy = 0.97f * (hy + y - hx); hx = y; e += hy * hy; q += py * py; }
    r.push_back(sqrt(e / 320)); pure.push_back(sqrt(q / 320));
  }
  Vad vad; vad.reset(); std::vector<char> sent(r.size()); bool was = true;
  for (size_t i = 0; i < r.size(); i++) { bool on = vad.feed(r[i]); sent[i] = on; if (on && !was) for (size_t j = i > Vad::PREROLL ? i - Vad::PREROLL : 0; j < i; j++) sent[j] = 1; was = on; }
  float top = *std::max_element(pure.begin(), pure.end()), lim = std::max(top / 10, room); int spoken = 0, missed = 0, idle = 0, waste = 0;
  for (size_t i = 0; i < r.size(); i++) { if (i >= from && i < to) { if (pure[i] > lim) { spoken++; missed += !sent[i]; } } else if (i > 100 && (i < from - 10 || i > to + 90)) { idle++; waste += sent[i]; } }
  printf("noise sent %3.0f%%  speech missed %5.1f%%  (loudest %5.0f, room %4.0f)\n", 100.0 * waste / idle, spoken ? 100.0 * missed / spoken : 0, top, room);
}
