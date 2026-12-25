// Shared DSP building blocks (no framework dependencies)
#pragma once
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <initializer_list>

namespace afx {

static constexpr double kPi = 3.14159265358979323846;
static constexpr double kSqrtHalf = 0.70710678118654752440;

inline float dbToGain(float db) { return std::pow(10.0f, db * 0.05f); }
inline float gainToDb(float g)  { return 20.0f * std::log10(std::max(g, 1e-9f)); }

// Biquad, transposed direct form II, double-precision state for low-frequency accuracy
struct Biquad {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    double z1 = 0, z2 = 0;

    void reset() { z1 = z2 = 0; }

    inline float process(float xin) {
        const double x = xin;
        const double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return (float)y;
    }

    void setNormalized(double B0, double B1, double B2, double A0, double A1, double A2) {
        b0 = B0 / A0; b1 = B1 / A0; b2 = B2 / A0; a1 = A1 / A0; a2 = A2 / A0;
    }

    // RBJ cookbook designs
    void lowpass(double fs, double f, double q) {
        const double w = 2 * kPi * clampF(f, fs), c = std::cos(w), al = std::sin(w) / (2 * q);
        setNormalized((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void highpass(double fs, double f, double q) {
        const double w = 2 * kPi * clampF(f, fs), c = std::cos(w), al = std::sin(w) / (2 * q);
        setNormalized((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
    }
    void allpass(double fs, double f, double q) {
        const double w = 2 * kPi * clampF(f, fs), c = std::cos(w), al = std::sin(w) / (2 * q);
        setNormalized(1 - al, -2 * c, 1 + al, 1 + al, -2 * c, 1 - al);
    }
    // constant 0 dB peak gain bandpass
    void bandpass(double fs, double f, double q) {
        const double w = 2 * kPi * clampF(f, fs), c = std::cos(w), al = std::sin(w) / (2 * q);
        setNormalized(al, 0, -al, 1 + al, -2 * c, 1 - al);
    }
    void peaking(double fs, double f, double q, double gainDb) {
        const double A = std::pow(10.0, gainDb / 40.0);
        const double w = 2 * kPi * clampF(f, fs), c = std::cos(w), al = std::sin(w) / (2 * q);
        setNormalized(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
    }

    // RBJ shelves (slope S = 1)
    void lowShelf(double fs, double f, double gainDb) {
        const double A = std::pow(10.0, gainDb / 40.0), w = 2 * kPi * clampF(f, fs), c = std::cos(w), sn = std::sin(w);
        const double al = sn / 2 * std::sqrt(2.0), sA = 2 * std::sqrt(A) * al;
        setNormalized(A * ((A + 1) - (A - 1) * c + sA), 2 * A * ((A - 1) - (A + 1) * c), A * ((A + 1) - (A - 1) * c - sA),
                      (A + 1) + (A - 1) * c + sA, -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - sA);
    }
    void highShelf(double fs, double f, double gainDb) {
        const double A = std::pow(10.0, gainDb / 40.0), w = 2 * kPi * clampF(f, fs), c = std::cos(w), sn = std::sin(w);
        const double al = sn / 2 * std::sqrt(2.0), sA = 2 * std::sqrt(A) * al;
        setNormalized(A * ((A + 1) + (A - 1) * c + sA), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sA),
                      (A + 1) - (A - 1) * c + sA, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sA);
    }
    void notch(double fs, double f, double q) {
        const double w = 2 * kPi * clampF(f, fs), c = std::cos(w), al = std::sin(w) / (2 * q);
        setNormalized(1, -2 * c, 1, 1 + al, -2 * c, 1 - al);
    }
    // ITU-R BS.1770 K-weighting, stage 1 (high shelf) and stage 2 (RLB high-pass), for any sample rate
    void kWeightShelf(double fs) {
        const double G = 3.999843853973347, f0 = 1681.974450955533, Q = 0.7071752369554196;
        const double K = std::tan(kPi * f0 / fs), Vh = std::pow(10.0, G / 20.0), Vb = std::pow(Vh, 0.4996667741545416);
        const double a0 = 1 + K / Q + K * K;
        setNormalized((Vh + Vb * K / Q + K * K), 2 * (K * K - Vh), (Vh - Vb * K / Q + K * K), a0, 2 * (K * K - 1), 1 - K / Q + K * K);
    }
    void kWeightHighpass(double fs) {
        const double f0 = 38.13547087602444, Q = 0.5003270373238773;
        const double K = std::tan(kPi * f0 / fs);
        setNormalized(1, -2, 1, 1 + K / Q + K * K, 2 * (K * K - 1), 1 - K / Q + K * K);
    }

    // magnitude response at frequency f (for analysis / EQ fitting)
    double magnitudeAt(double fs, double f) const {
        const double w = 2 * kPi * f / fs;
        const double cr1 = std::cos(w), ci1 = -std::sin(w);
        const double cr2 = std::cos(2 * w), ci2 = -std::sin(2 * w);
        const double nr = b0 + b1 * cr1 + b2 * cr2, ni = b1 * ci1 + b2 * ci2;
        const double dr = 1 + a1 * cr1 + a2 * cr2, di = a1 * ci1 + a2 * ci2;
        return std::sqrt((nr * nr + ni * ni) / (dr * dr + di * di));
    }

    static double clampF(double f, double fs) { return std::min(std::max(f, 5.0), fs * 0.49) / fs; }
};

// 4th-order Linkwitz-Riley = two cascaded 2nd-order Butterworth sections
struct LR4 {
    Biquad s1, s2;
    void setLowpass(double fs, double f)  { s1.lowpass(fs, f, kSqrtHalf);  s2 = s1; s2.reset(); s1.reset(); }
    void setHighpass(double fs, double f) { s1.highpass(fs, f, kSqrtHalf); s2 = s1; s2.reset(); s1.reset(); }
    // update coefficients without clearing state (for live parameter changes)
    void updLowpass(double fs, double f)  { Biquad t; t.lowpass(fs, f, kSqrtHalf);  copyCoef(t); }
    void updHighpass(double fs, double f) { Biquad t; t.highpass(fs, f, kSqrtHalf); copyCoef(t); }
    void copyCoef(const Biquad& t) {
        s1.b0 = s2.b0 = t.b0; s1.b1 = s2.b1 = t.b1; s1.b2 = s2.b2 = t.b2;
        s1.a1 = s2.a1 = t.a1; s1.a2 = s2.a2 = t.a2;
    }
    void reset() { s1.reset(); s2.reset(); }
    inline float process(float x) { return s2.process(s1.process(x)); }
};

// One-pole parameter smoother
struct Smoother {
    float cur = 0, target = 0, coef = 0.999f;
    void setTime(double fs, double ms) { coef = (float)std::exp(-1.0 / (fs * ms * 0.001)); }
    void snap(float v) { cur = target = v; }
    inline float next() { cur = target + (cur - target) * coef; return cur; }
};

} // namespace afx
