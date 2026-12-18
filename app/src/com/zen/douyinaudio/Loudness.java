package com.zen.douyinaudio;

import java.util.Locale;

// Shared adaptive loudness for every app (Zen rule: maximum volume
// without damaging the audio, same recipe for audio and video saves).
//
// The decoded PCM is analysed once: RMS, peak, crest factor, silence
// ratio, zero-crossing rate and spectral band energy (voice band
// 300-3400 Hz share + centroid, via Hann-windowed 2048-point FFTs).
// Content is classified music / voice / mixed and matched to a target:
//   music  RMS 0.36, soft compression above 0.70
//   voice  RMS 0.32, soft compression above 0.50 to tame crest
//   mixed  RMS 0.34, soft compression above 0.60 (voice prioritised:
//          overall gain only, music/voice balance is unchanged)
// Gain is capped at 10x with a 1.30x floor. The final tanh limiter
// has a hard 0.89 ceiling (AAC headroom; no gain after it), and
// enhancement is NEVER skipped: even already-loud
// audio gets the floor gain through compression+limiter so the saved
// file is always louder than the original without clipping damage.
// Only an upstream failure falls back to the original file.
final class Loudness {

    static final class Plan {
        String kind = "mixed";
        double rms, peak, crest, silence, zcr, voiceRatio, centroid;
        double target = 0.34, gain = 1.30;
        // 1.6bug52: per-plan limiter ceiling. Default 0.89 for
        // every app (verified levels unchanged); Kuaishou voice /
        // high-crest saves lower it (see Saver.enhanceAudio).
        double ceiling = 0.89;
        boolean skip = false;

        String diag() {
            return String.format(Locale.US,
                    "loudness class=%s rms=%.4f peak=%.3f crest=%.2f"
                    + " silence=%.3f zcr=%.4f voiceBand=%.3f centroid=%.0f"
                    + " target=%.2f gain=%.2f ceiling=%.2f skip=%s",
                    kind, rms, peak, crest, silence, zcr, voiceRatio,
                    centroid, target, gain, ceiling, skip);
        }

        double process(double x) {
            double v = x * gain;
            double a = Math.abs(v);
            // Soft compression for every class: reduce crest so the
            // RMS lift (including the 1.30x floor on already-loud
            // audio) does not just slam peaks into the limiter.
            double knee = "voice".equals(kind) ? 0.50
                    : "mixed".equals(kind) ? 0.60 : 0.70;
            double ratio = "voice".equals(kind) ? 0.40 : 0.45;
            if (a > knee) {
                v = Math.signum(v) * (knee + (a - knee) * ratio);
                a = Math.abs(v);
            }
            // Final stage: soft-knee tanh limiter whose asymptote
            // is the 0.89 hard ceiling. Nothing after this may add
            // gain; apply() also clamps the quantized PCM sample.
            // (1.5bug53: the ceiling was 0.75 in code while the
            // comment always said 0.89 — already-loud clips lost
            // peak level, e.g. a Kuaishou clip peaking at 1.0 came
            // out peaking at 0.75, so the loud passages sounded no
            // louder despite a real +4.5 dB RMS lift. 0.89 restores
            // the documented ceiling; still no hard clipping.)
            // 1.6bug52: tanh curve scales with the ceiling so a
            // lowered ceiling soft-limits instead of hard-clipping
            // at the new cap. At the default 0.89 this is exactly
            // the old 0.65/0.24 curve.
            double limStart = ceiling == 0.89 ? 0.65
                    : ceiling * 0.65 / 0.89;
            double limWidth = ceiling == 0.89 ? 0.24
                    : ceiling - limStart;
            if (a > limStart) {
                v = Math.signum(v) * (limStart + limWidth
                        * Math.tanh((a - limStart) / limWidth));
            }
            if (v > ceiling) v = ceiling;
            if (v < -ceiling) v = -ceiling;
            return v;
        }
    }

    static final class Analyzer {
        private long peak, totalSamples, frames, silentFrames, crossings;
        private double sumSq;
        private int prevSign;
        private int sampleRate = 44100;
        private final double[] window = new double[2048];
        private int winFill;
        private long winIndex;
        private double bandTotal, bandVoice, centroidNum, centroidDen;

        void addPcm(byte[] buf, int len, int channels, int rate) {
            if (rate > 0) sampleRate = rate;
            int ch = Math.max(1, channels);
            int frameBytes = 2 * ch;
            for (int off = 0; off + frameBytes <= len; off += frameBytes) {
                double mono = 0;
                for (int c = 0; c < ch; c++) {
                    int i = off + c * 2;
                    int s = (buf[i] & 0xff) | (buf[i + 1] << 8);
                    int a = s < 0 ? -s : s;
                    if (a > peak) peak = a;
                    sumSq += (double) s * (double) s;
                    totalSamples++;
                    mono += s / 32768.0;
                }
                mono /= ch;
                frames++;
                if (Math.abs(mono) < 0.01) silentFrames++;
                int sign = mono > 0.002 ? 1 : mono < -0.002 ? -1 : 0;
                if (sign != 0) {
                    if (prevSign != 0 && sign != prevSign) crossings++;
                    prevSign = sign;
                }
                window[winFill++] = mono;
                if (winFill == window.length) {
                    // Cap FFT work on long files: after 600 windows,
                    // analyse every 8th.
                    if (winIndex < 600 || winIndex % 8 == 0) spectrum();
                    winIndex++;
                    winFill = 0;
                }
            }
        }

        private void spectrum() {
            int n = window.length;
            double[] re = new double[n], im = new double[n];
            for (int i = 0; i < n; i++) {
                double hann = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1));
                re[i] = window[i] * hann;
            }
            fft(re, im);
            for (int k = 1; k < n / 2; k++) {
                double freq = (double) k * sampleRate / n;
                if (freq < 20 || freq > 16000) continue;
                double e = re[k] * re[k] + im[k] * im[k];
                bandTotal += e;
                if (freq >= 300 && freq <= 3400) bandVoice += e;
                centroidNum += freq * e;
                centroidDen += e;
            }
        }

        private static void fft(double[] re, double[] im) {
            int n = re.length;
            for (int i = 1, j = 0; i < n; i++) {
                int bit = n >> 1;
                for (; (j & bit) != 0; bit >>= 1) j ^= bit;
                j ^= bit;
                if (i < j) {
                    double t = re[i]; re[i] = re[j]; re[j] = t;
                    t = im[i]; im[i] = im[j]; im[j] = t;
                }
            }
            for (int len = 2; len <= n; len <<= 1) {
                double ang = -2 * Math.PI / len;
                double wr = Math.cos(ang), wi = Math.sin(ang);
                for (int i = 0; i < n; i += len) {
                    double cwr = 1, cwi = 0;
                    for (int k = 0; k < len / 2; k++) {
                        int u = i + k, v = u + len / 2;
                        double vr = re[v] * cwr - im[v] * cwi;
                        double vi = re[v] * cwi + im[v] * cwr;
                        re[v] = re[u] - vr; im[v] = im[u] - vi;
                        re[u] += vr; im[u] += vi;
                        double nwr = cwr * wr - cwi * wi;
                        cwi = cwr * wi + cwi * wr;
                        cwr = nwr;
                    }
                }
            }
        }

        Plan finish() {
            Plan p = new Plan();
            if (totalSamples == 0 || peak == 0 || frames == 0) return p;
            p.peak = peak / 32768.0;
            p.rms = Math.sqrt(sumSq / totalSamples) / 32768.0;
            p.crest = p.rms > 0 ? p.peak / p.rms : 0;
            p.silence = (double) silentFrames / frames;
            p.zcr = (double) crossings / frames;
            p.voiceRatio = bandTotal > 0 ? bandVoice / bandTotal : 0;
            p.centroid = centroidDen > 0 ? centroidNum / centroidDen : 0;

            // Classification heuristics. Voice: pauses between words,
            // high crest, energy concentrated in the voice band.
            // Music: continuous, lower crest, broader spectrum.
            // Anything in between (voice over BGM) is mixed.
            double voiceScore = 0;
            if (p.silence >= 0.20) voiceScore += 4;
            else if (p.silence >= 0.12) voiceScore += 2;
            else if (p.silence >= 0.06) voiceScore += 1;
            if (p.crest >= 4.5) voiceScore += 1.5;
            else if (p.crest >= 3.5) voiceScore += 0.5;
            if (p.voiceRatio >= 0.60) voiceScore += 2;
            else if (p.voiceRatio >= 0.48) voiceScore += 1;
            if (p.centroid >= 400 && p.centroid <= 2600) voiceScore += 0.5;
            if (p.silence < 0.04) voiceScore -= 1.5;
            if (p.voiceRatio < 0.30 && p.silence < 0.12) voiceScore -= 1.5;
            if (p.centroid > 3500) voiceScore -= 1;

            if (voiceScore >= 3.5) {
                p.kind = "voice";
                p.target = 0.32;
            } else if (voiceScore <= 0.5) {
                p.kind = "music";
                p.target = 0.36;
            } else {
                p.kind = "mixed";
                p.target = 0.34;
            }
            // Compression lowers RMS a little; compensate so the
            // result still lands near target. The 1.30x floor means
            // even already-loud audio is audibly lifted (through
            // compression+limiter, never hard clipping).
            // 1.5bug56: voice comp 1.12 -> 1.35. Measured on a real
            // Kuaishou voice clip (inRms 0.1627, target 0.32): gain
            // 2.20 realised RMS 0.269, not 0.32 — compression +
            // limiter eat ~16% of the lift, and the peak actually
            // fell (0.99 -> 0.91), so Zen heard no difference. A
            // bit-exact simulation of Plan.process() (validated
            // against the phone's saved file: gain 2.20 -> RMS
            // 0.272 sim vs 0.269 measured) shows comp 1.35 gives
            // gain ~2.66, realised RMS ~0.305, peak 0.889 pre-AAC
            // — inside the 0.28-0.32 band, still under the 0.89
            // ceiling. Music/mixed comps unchanged.
            // 1.5bug62 (REJECTED by Zen 2026-12-12 11:02, reverted):
            // raising music comp 1.05 -> 1.40 and mixed 1.08 -> 1.35
            // would lift an already-loud Lite music clip (rms 0.2558)
            // from +3.10 dB to +4.98 dB, but loudness is shared by
            // every app and Zen said the others are already tuned
            // well ("那算了，就这么用吧，本来别的都调好了"). Keep
            // music 1.05 / mixed 1.08; do not re-raise without his
            // explicit say-so. bug61 is the build to use.
            double comp = "voice".equals(p.kind) ? 1.35
                    : "mixed".equals(p.kind) ? 1.08 : 1.05;
            p.gain = Math.min(Math.max(p.target / p.rms * comp, 1.30), 10.0);
            p.skip = false;
            return p;
        }
    }

    // Apply a plan in place to a 16-bit PCM chunk.
    static void apply(byte[] buf, int len, Plan plan) {
        for (int i = 0; i + 1 < len; i += 2) {
            int s = (buf[i] & 0xff) | (buf[i + 1] << 8);
            double v = plan.process(s / 32768.0);
            int o = (int) Math.round(v * 32767);
            // Quantized hard ceiling: floor(ceiling * 32767); at
            // the default 0.89 that is 29162, so every PCM sample
            // handed to AAC is <= ceiling.
            // (1.5bug53: was 24575 = 0.75, contradicting this
            // comment; aligned to the documented 0.89.)
            int cap = (int) (plan.ceiling * 32767);
            if (o > cap) o = cap;
            if (o < -cap) o = -cap;
            buf[i] = (byte) (o & 0xff);
            buf[i + 1] = (byte) ((o >> 8) & 0xff);
        }
    }
}
