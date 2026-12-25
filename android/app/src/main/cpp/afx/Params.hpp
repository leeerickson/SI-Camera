// Audio Fixer - shared parameter table (used by DSP, plugin wrapper and UI)
#pragma once
#include <cstdint>

enum ParamId : uint32_t {
    pInputGain = 0,
    pSubAmount, pSubFreq,
    pAirAmount, pAirFreq,
    pXover1, pXover2, pXover3,

    // 4 bands x 6 params, laid out band-major
    pBandBase,
    // per band offsets:
    //   0 threshold, 1 ratio, 2 attack, 3 release, 4 gain, 5 width
    pOutputGain = pBandBase + 4 * 6,
    pLimiterOn,
    pCeiling,

    // simple-mode macros (scale the detailed settings)
    pGlue,        // 0..100, 50 = detailed settings as-is, 0 = no compression
    pWidthAll,    // 0..200 %, multiplies band widths (bass never widened)
    pTone,        // -100 dark .. +100 bright, tilts the band gains

    // output (meter) parameters
    pGR1, pGR2, pGR3, pGR4,
    pInLevel, pOutLevel,
    pBandLvl1, pBandLvl2, pBandLvl3, pBandLvl4,

    // live tools (appended so earlier sessions keep their parameter numbers)
    pClean,       // 0..100: low cut + hum removal + noise gate
    pSmooth,      // 0..100: de-esser
    pLevel,       // 0..100: auto level rider strength (range up to +-12 dB)
    pLowCutFreq,  // 20..200 Hz
    pHumFreq,     // 0 off, 1 = 50 Hz, 2 = 60 Hz
    pGateThresh,  // dBFS
    pGateRelease, // ms
    pDeessFreq,   // Hz
    pLevelTarget, // 0..3 -> -14, -16, -18, -23 LUFS
    pLevelSpeed,  // seconds
    // live-tool meters
    pGateGR, pDeessGR, pRiderGain, pLoudness,
    // appended in 1.10 (earlier sessions keep their parameter numbers)
    pDepth,       // 0..100: extra bass harmonics (90-320 Hz) on top of Weight, for small speakers

    kParamCount
};

enum BandParam : uint32_t { bThresh = 0, bRatio, bAttack, bRelease, bGain, bWidth, kBandParams };

inline constexpr uint32_t bandParam(uint32_t band, uint32_t which) { return pBandBase + band * kBandParams + which; }

struct ParamInfo {
    const char* name;
    const char* symbol;
    const char* unit;
    float min, max, def;
    bool log;      // logarithmic knob mapping
    bool toggle;   // on/off switch
    bool output;   // meter
};

// Defaults per band (low, low-mid, high-mid, high)
static const float kDefThresh[4]  = { -20.f, -20.f, -22.f, -24.f };
static const float kDefRatio[4]   = {   2.5f,  2.0f,  2.0f,   2.5f };
static const float kDefAttack[4]  = {  20.f,  12.f,   6.f,    3.f };
static const float kDefRelease[4] = { 200.f, 150.f, 100.f,   80.f };
static const float kDefWidth[4]   = {  60.f, 100.f, 115.f,  130.f };
static const char* const kBandNames[4] = { "Low", "LowMid", "HighMid", "High" };

inline ParamInfo getParamInfo(uint32_t i)
{
    switch (i) {
    case pInputGain: return { "Input",         "input",    "dB", -24.f,  24.f,    0.f, false, false, false };
    case pSubAmount: return { "Sub Octave",    "sub_amt",  "%",    0.f, 100.f,    0.f, false, false, false };
    case pSubFreq:   return { "Sub Source",    "sub_freq", "Hz",  50.f, 250.f,  120.f, true,  false, false };
    case pAirAmount: return { "Air Octave",    "air_amt",  "%",    0.f, 100.f,    0.f, false, false, false };
    case pAirFreq:   return { "Air Source",    "air_freq", "Hz", 2000.f, 10000.f, 5000.f, true, false, false };
    case pXover1:    return { "Crossover 1",   "xover1",   "Hz",  40.f,  500.f,  120.f, true,  false, false };
    case pXover2:    return { "Crossover 2",   "xover2",   "Hz", 300.f, 4000.f, 1000.f, true,  false, false };
    case pXover3:    return { "Crossover 3",   "xover3",   "Hz", 2000.f, 14000.f, 6000.f, true, false, false };
    case pOutputGain:return { "Output",        "output",   "dB", -24.f,  24.f,    0.f, false, false, false };
    case pLimiterOn: return { "Limiter",       "limiter",  "",     0.f,   1.f,    1.f, false, true,  false };
    case pCeiling:   return { "Ceiling",       "ceiling",  "dB", -12.f,   0.f,  -0.3f, false, false, false };
    case pGlue:      return { "Glue",          "glue",     "%",    0.f, 100.f,   50.f, false, false, false };
    case pWidthAll:  return { "Width",         "width",    "%",    0.f, 200.f,  100.f, false, false, false };
    case pTone:      return { "Tone",          "tone",     "",  -100.f, 100.f,    0.f, false, false, false };
    case pBandLvl1:  return { "Level Low",     "lvl1",     "dB", -60.f,   6.f,  -60.f, false, false, true };
    case pBandLvl2:  return { "Level LowMid",  "lvl2",     "dB", -60.f,   6.f,  -60.f, false, false, true };
    case pBandLvl3:  return { "Level HighMid", "lvl3",     "dB", -60.f,   6.f,  -60.f, false, false, true };
    case pBandLvl4:  return { "Level High",    "lvl4",     "dB", -60.f,   6.f,  -60.f, false, false, true };
    case pClean:       return { "Clean",        "clean",     "%",    0.f, 100.f,    0.f, false, false, false };
    case pSmooth:      return { "Smooth",       "smooth",    "%",    0.f, 100.f,    0.f, false, false, false };
    case pLevel:       return { "Level",        "level",     "%",    0.f, 100.f,    0.f, false, false, false };
    case pLowCutFreq:  return { "Low Cut",      "lowcut",    "Hz",  20.f, 200.f,   80.f, true,  false, false };
    case pHumFreq:     return { "Hum",          "hum",       "",     0.f,   2.f,    2.f, false, false, false };
    case pGateThresh:  return { "Gate Threshold","gate_thr", "dB",  -80.f, -20.f, -50.f, false, false, false };
    case pGateRelease: return { "Gate Release", "gate_rel",  "ms",  20.f, 1000.f, 200.f, true,  false, false };
    case pDeessFreq:   return { "De-ess Freq",  "deess",     "Hz", 3000.f, 10000.f, 6000.f, true, false, false };
    case pLevelTarget: return { "Level Target", "lvl_tgt",   "",     0.f,   3.f,    1.f, false, false, false };
    case pLevelSpeed:  return { "Level Speed",  "lvl_spd",   "s",   0.5f,  10.f,    3.f, true,  false, false };
    case pGateGR:      return { "Gate GR",      "gate_gr",   "dB",   0.f,  60.f,    0.f, false, false, true };
    case pDeessGR:     return { "De-ess GR",    "deess_gr",  "dB",   0.f,  24.f,    0.f, false, false, true };
    case pRiderGain:   return { "Rider Gain",   "rider",     "dB", -12.f,  12.f,    0.f, false, false, true };
    case pLoudness:    return { "Loudness",     "lufs",      "LUFS",-70.f,  0.f,  -70.f, false, false, true };
    case pDepth:       return { "Depth",        "depth",     "%",    0.f, 100.f,    0.f, false, false, false };
    case pGR1:       return { "GR Low",        "gr1",      "dB",   0.f,  30.f,    0.f, false, false, true };
    case pGR2:       return { "GR LowMid",     "gr2",      "dB",   0.f,  30.f,    0.f, false, false, true };
    case pGR3:       return { "GR HighMid",    "gr3",      "dB",   0.f,  30.f,    0.f, false, false, true };
    case pGR4:       return { "GR High",       "gr4",      "dB",   0.f,  30.f,    0.f, false, false, true };
    case pInLevel:   return { "Input Level",   "in_lvl",   "dB", -60.f,   6.f,  -60.f, false, false, true };
    case pOutLevel:  return { "Output Level",  "out_lvl",  "dB", -60.f,   6.f,  -60.f, false, false, true };
    default: break;
    }
    if (i >= pBandBase && i < pOutputGain) {
        const uint32_t b = (i - pBandBase) / kBandParams;
        const uint32_t w = (i - pBandBase) % kBandParams;
        static const char* names[4][6] = {
            {"Low Threshold","Low Ratio","Low Attack","Low Release","Low Gain","Low Width"},
            {"LowMid Threshold","LowMid Ratio","LowMid Attack","LowMid Release","LowMid Gain","LowMid Width"},
            {"HighMid Threshold","HighMid Ratio","HighMid Attack","HighMid Release","HighMid Gain","HighMid Width"},
            {"High Threshold","High Ratio","High Attack","High Release","High Gain","High Width"} };
        static const char* syms[4][6] = {
            {"b1_thr","b1_ratio","b1_att","b1_rel","b1_gain","b1_width"},
            {"b2_thr","b2_ratio","b2_att","b2_rel","b2_gain","b2_width"},
            {"b3_thr","b3_ratio","b3_att","b3_rel","b3_gain","b3_width"},
            {"b4_thr","b4_ratio","b4_att","b4_rel","b4_gain","b4_width"} };
        switch (w) {
        case bThresh:  return { names[b][w], syms[b][w], "dB", -60.f,    0.f, kDefThresh[b],  false, false, false };
        case bRatio:   return { names[b][w], syms[b][w], ":1",   1.f,   20.f, kDefRatio[b],   true,  false, false };
        case bAttack:  return { names[b][w], syms[b][w], "ms",  0.1f,  100.f, kDefAttack[b],  true,  false, false };
        case bRelease: return { names[b][w], syms[b][w], "ms",  10.f, 1000.f, kDefRelease[b], true,  false, false };
        case bGain:    return { names[b][w], syms[b][w], "dB", -12.f,   12.f, 0.f,            false, false, false };
        case bWidth:   return { names[b][w], syms[b][w], "%",    0.f,  200.f, kDefWidth[b],   false, false, false };
        }
    }
    return { "?", "unknown", "", 0.f, 1.f, 0.f, false, false, false };
}

static const float kLevelTargets[4] = { -14.f, -16.f, -18.f, -23.f };
inline bool isIntegerParam(uint32_t i) { return i == pHumFreq || i == pLevelTarget; }
