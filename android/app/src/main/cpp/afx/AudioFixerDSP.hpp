// Audio Fixer DSP engine
//   input gain -> + sub octave (octave down) + air octave (octave up)
//   -> 4-band Linkwitz-Riley split -> per-band compressor + stereo width
//   -> sum -> output gain -> peak limiter
#pragma once
#include "DspCommon.hpp"
#include "Params.hpp"

namespace afx {

// 90-degree phase-difference network (Olli Niemitalo). Two allpass chains whose
// outputs differ by ~90 degrees across nearly the whole band: an IIR Hilbert pair.
struct HilbertPair {
    struct Sec { double c = 0, x1 = 0, x2 = 0, y1 = 0, y2 = 0;
        inline double proc(double x) { const double y = c * (x + y2) - x2; x2 = x1; x1 = x; y2 = y1; y1 = y; return y; } };
    Sec a[4], b[4];
    double aDelay = 0;
    HilbertPair() {
        static const double ca[4] = { 0.6923878, 0.9360654322959, 0.9882295226860, 0.9987488452737 };
        static const double cb[4] = { 0.4021921162426, 0.8561710882420, 0.9722909545651, 0.9952884791278 };
        for (int i = 0; i < 4; ++i) { a[i].c = ca[i] * ca[i]; b[i].c = cb[i] * cb[i]; }
    }
    void reset() { for (int i = 0; i < 4; ++i) { a[i].x1 = a[i].x2 = a[i].y1 = a[i].y2 = 0; b[i].x1 = b[i].x2 = b[i].y1 = b[i].y2 = 0; } aDelay = 0; }
    inline void process(double x, double& I, double& Q) {
        double ya = x, yb = x;
        for (int i = 0; i < 4; ++i) { ya = a[i].proc(ya); yb = b[i].proc(yb); }
        I = aDelay; aDelay = ya; Q = yb;   // path A delayed one sample -> 90 deg vs path B
    }
};

class AudioFixerEngine {
public:
    float params[kParamCount] = {};
    // meters (read after process)
    float meterGR[4] = { 0, 0, 0, 0 };  // dB of gain reduction (positive)
    float meterIn = -60.f, meterOut = -60.f;
    float meterBand[4] = { -60.f, -60.f, -60.f, -60.f };   // band output peak, dB
    float meterGateGR = 0.f, meterDeessGR = 0.f, meterRider = 0.f, meterLufs = -70.f;

    AudioFixerEngine() {
        for (uint32_t i = 0; i < kParamCount; ++i) params[i] = getParamInfo(i).def;
        setSampleRate(48000.0);
    }

    void setParam(uint32_t i, float v) {
        if (i >= kParamCount) return;
        params[i] = v;
        if (i == pSubFreq || i == pAirFreq || i == pXover1 || i == pXover2 || i == pXover3 ||
            i == pLowCutFreq || i == pHumFreq || i == pDeessFreq) fFiltersDirty = true;
    }

    void setSampleRate(double fs) {
        fs_ = fs;
        updateFilters(true);
        reset();
    }

    void reset() {
        for (int c = 0; c < 2; ++c) {
            ch[c] = Channel{};
            ch[c].hil.reset();
        }
        updateFilters(true);
        subSign = 1.f; subArmed = false; subEnv = 0.f;
        subSrcLP.reset(); subSrcHP.reset(); subOutLP.reset(); subOutHP.reset();
        for (int b = 0; b < 4; ++b) { bandEnvDb[b] = 0.f; bandDet[b] = 0.f; }
        limGain = 1.f;
        gateEnv = 0.f; gateDb = 0.f; gateHold = 0;
        deDet.reset(); deEnvHF = deEnvFull = 0.f; deGr = 0.f;
        for (int c = 0; c < 2; ++c) { lcHP[c].reset(); for (auto& n : hum[c]) n.reset(); deLP[c].reset(); deHP[c].reset();
                                      rk1[c].reset(); rk2[c].reset(); ok1[c].reset(); ok2[c].reset(); }
        riderDb = 0.f; riderAvgE = -1.0; riderBlkE = 0.0; riderBlkN = 0;
        outBlkE = 0.0; outBlkN = 0; outRingPos = 0; outRingFill = 0;
        for (double& e : outRing) e = 0.0;
        // snap smoothers to current values
        const double sm = 20.0;
        sIn.setTime(fs_, sm);   sIn.snap(dbToGain(params[pInputGain]));
        sOut.setTime(fs_, sm);  sOut.snap(dbToGain(params[pOutputGain]));
        sSub.setTime(fs_, sm);  sSub.snap(subGainFromParam());
        sAir.setTime(fs_, sm);  sAir.snap(airGainFromParam());
        sDepth.setTime(fs_, sm); sDepth.snap(depthGainFromParam());
        sOct.setTime(fs_, sm);  sOct.snap(octGainFromParam());
        sUp.setTime(fs_, sm);   sUp.snap(upGainFromParam());
        sExc.setTime(fs_, sm);  sExc.snap(excGainFromParam());
        for (int b = 0; b < 4; ++b) {
            sBandGain[b].setTime(fs_, sm);  sBandGain[b].snap(params[bandParam(b, bGain)] + (b == 0 ? -4.f : b == 1 ? -1.5f : b == 2 ? 1.5f : 4.f) * params[pTone] * 0.01f);
            sWidth[b].setTime(fs_, sm);     sWidth[b].snap(params[bandParam(b, bWidth)] * 0.01f);
        }
    }

    void process(const float* inL, const float* inR, float* outL, float* outR, uint32_t n) {
        if (fFiltersDirty) updateFilters(false);

        sIn.target  = dbToGain(params[pInputGain]);
        sOut.target = dbToGain(params[pOutputGain]);
        sSub.target = subGainFromParam();
        sAir.target = airGainFromParam();
        sDepth.target = depthGainFromParam();
        sOct.target = octGainFromParam(); sUp.target = upGainFromParam(); sExc.target = excGainFromParam();
        float thr[4], slope[4], attC[4], relC[4];
        // simple-mode macros
        const float glueK = std::min(2.f, std::max(0.f, params[pGlue] / 50.f));   // 0..2, 1 = as set
        const float widthK = std::max(0.f, params[pWidthAll] * 0.01f);
        static const float kTilt[4] = { -4.f, -1.5f, 1.5f, 4.f };
        const float tone = params[pTone] * 0.01f;
        for (int b = 0; b < 4; ++b) {
            sBandGain[b].target = params[bandParam(b, bGain)] + kTilt[b] * tone;
            const float w = params[bandParam(b, bWidth)] * 0.01f;
            sWidth[b].target = (b == 0) ? w * std::min(1.f, widthK) : std::min(2.5f, w * widthK);
            const float ratio = 1.f + (std::max(1.0f, params[bandParam(b, bRatio)]) - 1.f) * glueK;
            thr[b]   = params[bandParam(b, bThresh)] + (1.f - glueK) * 6.f;
            slope[b] = 1.0f / ratio - 1.0f;
            attC[b]  = (float)std::exp(-1.0 / (fs_ * std::max(0.05f, params[bandParam(b, bAttack)]) * 0.001));
            relC[b]  = (float)std::exp(-1.0 / (fs_ * std::max(1.0f, params[bandParam(b, bRelease)]) * 0.001));
        }
        float detRel[4];
        static const float kDetMs[4] = { 30.f, 12.f, 5.f, 2.f };
        for (int b = 0; b < 4; ++b) detRel[b] = (float)std::exp(-1.0 / (fs_ * kDetMs[b] * 0.001));
        const bool  limOn   = params[pLimiterOn] > 0.5f;
        const float ceiling = dbToGain(params[pCeiling]);
        const float limRel  = (float)std::exp(-1.0 / (fs_ * 0.080));
        const float envAtt  = (float)std::exp(-1.0 / (fs_ * 0.002));
        const float envRel  = (float)std::exp(-1.0 / (fs_ * 0.050));
        const float knee = 6.0f;

        float peakIn = 0.f, peakOut = 0.f, maxGR[4] = { 0, 0, 0, 0 }, bandPk[4] = { 0, 0, 0, 0 };

        // ---- live tools, per block ----
        const float clean = std::max(0.f, std::min(1.f, params[pClean] * 0.01f));
        const float lcMix = std::min(1.f, clean * 10.f);                         // low cut fades in over the first 10%
        const float humMix = (params[pHumFreq] > 0.5f) ? std::min(1.f, clean * 2.f) : 0.f;
        const float gateRange = clean * 40.f;                                    // up to 40 dB of noise reduction
        const float gateThr = params[pGateThresh];
        const float gateEnvRel = (float)std::exp(-1.0 / (fs_ * 0.020));
        const float gateOpen = (float)std::exp(-1.0 / (fs_ * 0.002));
        const float gateClose = (float)std::exp(-1.0 / (fs_ * std::max(1.f, params[pGateRelease]) * 0.001));
        const uint32_t gateHoldN = (uint32_t)(fs_ * 0.05);
        const float smooth = std::max(0.f, std::min(1.f, params[pSmooth] * 0.01f));
        const float deMix = std::min(1.f, smooth * 20.f);
        const float deAtt = (float)std::exp(-1.0 / (fs_ * 0.0005)), deRel = (float)std::exp(-1.0 / (fs_ * 0.050));
        const float deGrAtt = (float)std::exp(-1.0 / (fs_ * 0.001)), deGrRel = (float)std::exp(-1.0 / (fs_ * 0.060));
        const float level = std::max(0.f, std::min(1.f, params[pLevel] * 0.01f));
        const float riderRange = level * 12.f;
        const int tIdx = std::max(0, std::min(3, (int)std::lround(params[pLevelTarget])));
        const float target = kLevelTargets[tIdx];
        const float riderSlew = (float)(1.0 - std::exp(-1.0 / (fs_ * 0.8)));     // gain glides, ~0.8 s
        const uint32_t blkLen = (uint32_t)(fs_ * 0.1);                            // 100 ms loudness blocks
        float maxGateGR = 0.f, maxDeGR = 0.f;

        for (uint32_t i = 0; i < n; ++i) {
            const float gIn = sIn.next();
            float x[2] = { inL[i] * gIn, inR[i] * gIn };
            peakIn = std::max(peakIn, std::max(std::fabs(x[0]), std::fabs(x[1])));

            // ---------- Clean: low cut, hum notches, noise gate ----------
            for (int c = 0; c < 2; ++c) {
                const float h = lcHP[c].process(x[c]);
                x[c] += lcMix * (h - x[c]);
                float n = x[c];
                for (auto& f : hum[c]) n = f.process(n);
                x[c] += humMix * (n - x[c]);
            }
            if (gateRange > 0.01f) {
                const float a = std::max(std::fabs(x[0]), std::fabs(x[1]));
                gateEnv = a > gateEnv ? a : gateEnv * gateEnvRel;
                const float lvl = gainToDb(gateEnv);
                float tgt = 0.f;
                if (lvl < gateThr) { if (gateHold > 0) --gateHold; else tgt = std::max(-gateRange, (lvl - gateThr) * 3.f); }   // 1:4 expander
                else gateHold = gateHoldN;
                gateDb = tgt < gateDb ? gateClose * gateDb + (1 - gateClose) * tgt : gateOpen * gateDb + (1 - gateOpen) * tgt;
                const float g = dbToGain(gateDb);
                x[0] *= g; x[1] *= g;
                maxGateGR = std::max(maxGateGR, -gateDb);
            } else gateDb = 0.f;

            // ---------- Smooth: de-esser (split band, ratio-based detection) ----------
            if (deMix > 0.f) {
                const float mono = 0.5f * (x[0] + x[1]);
                const float hf = std::fabs(deDet.process(mono)), full = std::fabs(mono);
                deEnvHF   = hf   > deEnvHF   ? deAtt * deEnvHF   + (1 - deAtt) * hf   : deRel * deEnvHF   + (1 - deRel) * hf;
                deEnvFull = full > deEnvFull ? deAtt * deEnvFull + (1 - deAtt) * full : deRel * deEnvFull + (1 - deRel) * full;
                const float rel = gainToDb(deEnvHF) - gainToDb(deEnvFull);   // how much of the signal is "s" energy
                float tgt = 0.f;
                if (deEnvHF > 0.003f) tgt = std::max(0.f, std::min(12.f, (rel + 10.f) * 2.f)) * smooth;
                deGr = tgt > deGr ? deGrAtt * deGr + (1 - deGrAtt) * tgt : deGrRel * deGr + (1 - deGrRel) * tgt;
                const float g = dbToGain(-deGr);
                for (int c = 0; c < 2; ++c) {
                    const float split = deLP[c].process(x[c]) + deHP[c].process(x[c]) * g;
                    x[c] += deMix * (split - x[c]);
                }
                maxDeGR = std::max(maxDeGR, deGr);
            } else deGr = 0.f;

            // ---------- Sub octave (octave down, mono) ----------
            const float gSub = sSub.next();
            const float gDepth = sDepth.next(), gOct = sOct.next();
            float sub = 0.f;
            {
                const float src = subSrcLP.process(subSrcHP.process(0.5f * (x[0] + x[1])));
                const float a = std::fabs(src);
                subEnv = a > subEnv ? envAtt * subEnv + (1 - envAtt) * a : envRel * subEnv + (1 - envRel) * a;
                const float h = std::max(subEnv * 0.05f, 1e-6f);
                // flip-flop divider: toggle on every positive-going zero crossing (with hysteresis)
                if (src < -h) subArmed = true;
                else if (subArmed && src > h) { subSign = -subSign; subArmed = false; }
                const float oct = subOutHP.process(subOutLP.process(src * subSign));
                // bass harmonics (90-320 Hz): the ear hears the missing low fundamental from these,
                // so Weight comes through even on speakers that can't play the octave below
                // Chebyshev polynomials of the normalised bass make pure 2nd and 3rd harmonics,
                // with none of the original note (which would partly cancel the dry bass)
                const float d = std::max(-1.f, std::min(1.f, src / (subEnv * 1.15f + 1e-4f)));
                const float t2 = 2.f * d * d - 1.f, t3 = (4.f * d * d - 3.f) * d;
                const float body = bodyLP.process(bodyHP.process((t2 * 0.8f + t3 * 0.5f) * subEnv));
                // Depth adds more of the same harmonics on its own, without the octave below
                sub = oct * gOct + body * 1.2f * gSub + body * gDepth;
            }

            // ---------- Air octave (octave up, per channel) ----------
            const float gAir = sAir.next(), gUp = sUp.next(), gExc = sExc.next();
            float y[2], enh[2];
            for (int c = 0; c < 2; ++c) {
                Channel& C = ch[c];
                const float src = C.airSrcLP.process(C.airSrcHP.process(x[c]));
                double I, Q;
                C.hil.process(src, I, Q);
                // analytic signal squared, re-normalised: doubles every frequency, keeps amplitude
                const double mag = std::sqrt(I * I + Q * Q) + 1e-12;
                const float up = (float)((I * I - Q * Q) / mag);
                // exciter: normalised saturation of the top band adds harmonics in the audible air range.
                // Most of the input itself is taken back out, so it adds harmonics rather than the original note.
                const float a = std::fabs(src);
                C.airEnv = a > C.airEnv ? envAtt * C.airEnv + (1 - envAtt) * a : envRel * C.airEnv + (1 - envRel) * a;
                const float dn = src / (C.airEnv + 1e-4f);
                const float excite = C.exciteHP.process((std::tanh(3.f * dn) - 1.0f * dn) * C.airEnv);
                // gentle lift of the existing top end (a shelf made by adding a high-passed copy)
                const float shelf = C.shelfHP.process(x[c]);
                enh[c] = sub + C.airOutHP.process(up) * gUp + excite * gExc + shelf * 0.75f * gAir;
                y[c] = x[c];   // Weight and Air are added after the compressor so it can't flatten them
            }

            // ---------- 4-band split ----------
            float band[4][2];
            for (int c = 0; c < 2; ++c) {
                Channel& C = ch[c];
                float lo = C.x2lp.process(y[c]);
                float hi = C.x2hp.process(y[c]);
                lo = C.ap3.process(lo);
                hi = C.ap1.process(hi);
                band[0][c] = C.x1lp.process(lo);
                band[1][c] = C.x1hp.process(lo);
                band[2][c] = C.x3lp.process(hi);
                band[3][c] = C.x3hp.process(hi);
            }

            // ---------- per-band compression + width ----------
            float sumL = 0.f, sumR = 0.f;
            for (int b = 0; b < 4; ++b) {
                // peak-hold level detector (instant attack, short per-band release), then log-domain smoothing
                const float raw = std::max(std::fabs(band[b][0]), std::fabs(band[b][1]));
                float& det = bandDet[b];
                det = raw > det ? raw : det * detRel[b];
                const float lvlDb = gainToDb(det);
                const float over = lvlDb - thr[b];
                float gr;
                if (2.f * over < -knee) gr = 0.f;
                else if (2.f * std::fabs(over) <= knee) { const float t = over + knee * 0.5f; gr = slope[b] * t * t / (2.f * knee); }
                else gr = slope[b] * over;
                float& env = bandEnvDb[b];
                env = (gr < env) ? attC[b] * env + (1 - attC[b]) * gr : relC[b] * env + (1 - relC[b]) * gr;
                maxGR[b] = std::max(maxGR[b], -env);

                const float g = dbToGain(env + sBandGain[b].next());
                const float w = sWidth[b].next();
                const float L = band[b][0] * g, R = band[b][1] * g;
                bandPk[b] = std::max(bandPk[b], std::max(std::fabs(L), std::fabs(R)));
                const float M = 0.5f * (L + R), S = 0.5f * (L - R) * w;
                sumL += M + S;
                sumR += M - S;
            }

            sumL += enh[0]; sumR += enh[1];

            // ---------- Level: auto rider toward the loudness target ----------
            {
                const float kl = rk2[0].process(rk1[0].process(sumL)), kr = rk2[1].process(rk1[1].process(sumR));
                riderBlkE += (double)kl * kl + (double)kr * kr;
                if (++riderBlkN >= blkLen) {
                    const double e = riderBlkE / riderBlkN;
                    riderBlkE = 0.0; riderBlkN = 0;
                    const double blkLufs = -0.691 + 10.0 * std::log10(e + 1e-20);
                    // only learn from real program material: skip silence and pauses
                    const double avgLufs = riderAvgE > 0 ? -0.691 + 10.0 * std::log10(riderAvgE) : -70.0;
                    if (blkLufs > -55.0 && (riderAvgE < 0 || blkLufs > avgLufs - 20.0)) {
                        const double k = 1.0 - std::exp(-0.1 / std::max(0.5f, params[pLevelSpeed]));
                        riderAvgE = riderAvgE < 0 ? e : riderAvgE + (e - riderAvgE) * k;
                    }
                    if (riderAvgE > 0) {
                        const float in = (float)(-0.691 + 10.0 * std::log10(riderAvgE));
                        riderWant = std::max(-riderRange, std::min(riderRange, target - in));
                    }
                }
                const float want = riderRange > 0.f ? riderWant : 0.f;
                riderDb += (want - riderDb) * riderSlew;
                const float g = dbToGain(riderDb);
                sumL *= g; sumR *= g;
            }

            // ---------- output + limiter ----------
            const float gOut = sOut.next();
            float oL = sumL * gOut, oR = sumR * gOut;
            if (limOn) {
                const float pk = std::max(std::fabs(oL), std::fabs(oR));
                const float target = pk > ceiling ? ceiling / pk : 1.f;
                limGain = (target < limGain) ? target : target + (limGain - target) * limRel;
                oL *= limGain; oR *= limGain;
                oL = std::min(std::max(oL, -ceiling), ceiling);
                oR = std::min(std::max(oR, -ceiling), ceiling);
            }
            outL[i] = oL; outR[i] = oR;
            // loudness readout of what actually leaves the plugin (short-term, 3 s)
            {
                const float kl = ok2[0].process(ok1[0].process(oL)), kr = ok2[1].process(ok1[1].process(oR));
                outBlkE += (double)kl * kl + (double)kr * kr;
                if (++outBlkN >= blkLen) {
                    outRing[outRingPos] = outBlkE / outBlkN;
                    outRingPos = (outRingPos + 1) % kRing; outRingFill = std::min(kRing, outRingFill + 1);
                    outBlkE = 0.0; outBlkN = 0;
                    double sum = 0; for (int r = 0; r < outRingFill; ++r) sum += outRing[r];
                    meterLufs = (float)std::max(-70.0, -0.691 + 10.0 * std::log10(sum / outRingFill + 1e-20));
                }
            }
            peakOut = std::max(peakOut, std::max(std::fabs(oL), std::fabs(oR)));
        }

        for (int b = 0; b < 4; ++b) { meterGR[b] = maxGR[b]; meterBand[b] = std::max(-60.f, gainToDb(bandPk[b])); }
        meterGateGR = maxGateGR; meterDeessGR = maxDeGR; meterRider = riderDb;
        meterIn  = std::max(-60.f, gainToDb(peakIn));
        meterOut = std::max(-60.f, gainToDb(peakOut));
    }

private:
    struct Channel {
        LR4 x2lp, x2hp, x1lp, x1hp, x3lp, x3hp;
        Biquad ap1, ap3;
        LR4 airSrcHP, airSrcLP, airOutHP;
        Biquad exciteHP, shelfHP;
        float airEnv = 0.f;
        HilbertPair hil;
    };

    double fs_ = 48000.0;
    bool fFiltersDirty = true;
    Channel ch[2];
    LR4 subSrcLP, subOutLP;
    Biquad bodyHP, bodyLP;
    Biquad subSrcHP, subOutHP;
    float subSign = 1.f, subEnv = 0.f;
    bool subArmed = false;
    float bandEnvDb[4] = { 0, 0, 0, 0 };
    float bandDet[4]   = { 0, 0, 0, 0 };
    float limGain = 1.f;
    Smoother sIn, sOut, sSub, sAir, sDepth, sOct, sUp, sExc, sBandGain[4], sWidth[4];

    // live tools
    Biquad lcHP[2], hum[2][4];
    float gateEnv = 0.f, gateDb = 0.f; uint32_t gateHold = 0;
    Biquad deDet; LR4 deLP[2], deHP[2];
    float deEnvHF = 0.f, deEnvFull = 0.f, deGr = 0.f;
    Biquad rk1[2], rk2[2], ok1[2], ok2[2];
    float riderDb = 0.f, riderWant = 0.f;
    double riderAvgE = -1.0, riderBlkE = 0.0; uint32_t riderBlkN = 0;
    static constexpr int kRing = 30;
    double outRing[kRing] = {}, outBlkE = 0.0; uint32_t outBlkN = 0; int outRingPos = 0, outRingFill = 0;

    float subGainFromParam() const { return params[pSubAmount] * 0.01f * 2.0f; }
    float airGainFromParam() const { return params[pAirAmount] * 0.01f * 1.2f; }
    // Weight's octave below, Air's octave above and its exciter: strong early on the knob, matched to the Recital
    // Show Player: at 30% Weight's sub note is about 2 dB under the bass and Air's octave about 2 dB under the highs;
    // at 100% both are 4-5 dB over.
    float octGainFromParam() const { return 2.72f * std::pow(std::max(0.f, params[pSubAmount] * 0.01f), 0.6f); }
    float upGainFromParam() const  { return 3.10f * std::pow(std::max(0.f, params[pAirAmount] * 0.01f), 0.7f); }
    float excGainFromParam() const { return 4.40f * std::pow(std::max(0.f, params[pAirAmount] * 0.01f), 0.4f); }
    float depthGainFromParam() const { return params[pDepth] * 0.01f * 2.4f; }   // 30% = about what Weight 30% adds

    void updateFilters(bool hard) {
        fFiltersDirty = false;
        float x2 = params[pXover2];
        float x1 = std::min(params[pXover1], x2 * 0.8f);
        float x3 = std::max(params[pXover3], x2 * 1.25f);
        x3 = std::min(x3, (float)(fs_ * 0.45));
        const double airF = std::min((double)params[pAirFreq], fs_ * 0.2);
        const double airTop = std::min(fs_ * 0.23, 20000.0);
        const double subF = params[pSubFreq];

        for (int c = 0; c < 2; ++c) {
            Channel& C = ch[c];
            if (hard) {
                C.x1lp.setLowpass(fs_, x1); C.x1hp.setHighpass(fs_, x1);
                C.x2lp.setLowpass(fs_, x2); C.x2hp.setHighpass(fs_, x2);
                C.x3lp.setLowpass(fs_, x3); C.x3hp.setHighpass(fs_, x3);
                C.airSrcHP.setHighpass(fs_, airF);
                C.airSrcLP.setLowpass(fs_, std::max(airTop, airF * 1.5));
                C.airOutHP.setHighpass(fs_, std::min(airF * 1.6, fs_ * 0.45));
            } else {
                C.x1lp.updLowpass(fs_, x1); C.x1hp.updHighpass(fs_, x1);
                C.x2lp.updLowpass(fs_, x2); C.x2hp.updHighpass(fs_, x2);
                C.x3lp.updLowpass(fs_, x3); C.x3hp.updHighpass(fs_, x3);
                C.airSrcHP.updHighpass(fs_, airF);
                C.airSrcLP.updLowpass(fs_, std::max(airTop, airF * 1.5));
                C.airOutHP.updHighpass(fs_, std::min(airF * 1.6, fs_ * 0.45));
            }
            setAllpassKeepState(C.ap1, x1);
            setAllpassKeepState(C.ap3, x3);
        }
        if (hard) { subSrcLP.setLowpass(fs_, subF); subOutLP.setLowpass(fs_, subF * 0.6); }
        else      { subSrcLP.updLowpass(fs_, subF); subOutLP.updLowpass(fs_, subF * 0.6); }
        setHP2KeepState(subSrcHP, 30.0);
        setHP2KeepState(subOutHP, 20.0);
        setHP2KeepState(bodyHP, 90.0);
        { const double z1 = bodyLP.z1, z2 = bodyLP.z2; bodyLP.lowpass(fs_, 320.0, kSqrtHalf); bodyLP.z1 = z1; bodyLP.z2 = z2; }
        for (int c = 0; c < 2; ++c) {
            setHP2KeepState(ch[c].exciteHP, std::min(airF * 1.5, fs_ * 0.45));
            setHP2KeepState(ch[c].shelfHP,  std::min(airF * 1.2, fs_ * 0.45));
        }

        // live tools
        const double humF = params[pHumFreq] > 1.5f ? 60.0 : 50.0;
        const double deF = std::min((double)params[pDeessFreq], fs_ * 0.4);
        for (int c = 0; c < 2; ++c) {
            setHP2KeepState(lcHP[c], params[pLowCutFreq]);
            for (int h = 0; h < 4; ++h) {           // fundamental + 3 harmonics, narrow notches
                const double z1 = hum[c][h].z1, z2 = hum[c][h].z2;
                hum[c][h].notch(fs_, humF * (h + 1), h == 0 ? 25.0 : 18.0);
                hum[c][h].z1 = z1; hum[c][h].z2 = z2;
            }
            // the cut covers the whole sibilant band: split a little below the detection frequency
            if (hard) { deLP[c].setLowpass(fs_, deF * 0.7); deHP[c].setHighpass(fs_, deF * 0.7); }
            else      { deLP[c].updLowpass(fs_, deF * 0.7); deHP[c].updHighpass(fs_, deF * 0.7); }
            if (hard) { rk1[c].kWeightShelf(fs_); rk2[c].kWeightHighpass(fs_); ok1[c] = rk1[c]; ok2[c] = rk2[c]; }
        }
        setHP2KeepState(deDet, deF);
    }

    void setAllpassKeepState(Biquad& bq, double f) { const double z1 = bq.z1, z2 = bq.z2; bq.allpass(fs_, f, kSqrtHalf); bq.z1 = z1; bq.z2 = z2; }
    void setHP2KeepState(Biquad& bq, double f)     { const double z1 = bq.z1, z2 = bq.z2; bq.highpass(fs_, f, kSqrtHalf); bq.z1 = z1; bq.z2 = z2; }
};

} // namespace afx
