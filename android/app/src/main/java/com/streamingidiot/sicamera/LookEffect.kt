@file:Suppress("UnsafeOptInUsageError")

package com.streamingidiot.sicamera

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/** The three SI looks plus Natural, the same maths as the iPhone app's Looks.swift. */
enum class Look(val label: String, val blurb: String) {
    NATURAL("Natural", "Clean, as shot"),
    CRISP("Crisp", "Clear, punchy and colourful"),
    FILM("Film", "Soft, buttery texture, long roll-off, creamy skin (ARRI spirit)"),
    POLAROID("Polaroid '80s", "Old instant print: amber, teal blacks, cyan skies"),
}

/**
 * Which way is up in the frames the effect sees, for the graduated sky filter. Frames may
 * arrive as stored (raw, still needing [rawRotation] degrees clockwise to stand upright) or
 * already turned by the pipeline (then needing [turnedRotation]). The frame's shape tells
 * which: raw frames are landscape exactly when [rawLandscape]. The camera updates the
 * rotations as the phone turns.
 */
class SkyFrame(@Volatile var rawRotation: Int, @Volatile var turnedRotation: Int, val rawLandscape: Boolean) {
    fun up(frameW: Int, frameH: Int): FloatArray {
        val r = if ((frameW > frameH) == rawLandscape) rawRotation else turnedRotation
        return when (((r % 360) + 360) % 360) {
            90 -> floatArrayOf(-1f, 0f)    // the frame's left edge is the top of the world
            180 -> floatArrayOf(0f, -1f)
            270 -> floatArrayOf(1f, 0f)
            else -> floatArrayOf(0f, 1f)
        }
    }
    companion object { val UPRIGHT = SkyFrame(0, 0, true) }
}

/**
 * The matte border: a very soft dark edge all round the frame (like a print's dark matte, or
 * a gentle vignette that follows the frame's shape rather than an oval). One setting shared
 * by video, photos, Clips and export.
 */
object Matte {
    val LABELS = listOf("Off", "Soft", "Deep")
    /** How much light the very edge loses: Soft about 1 stop, Deep about 1.7 stops. */
    fun density(level: Int) = when (level) { 1 -> 0.5f; 2 -> 0.7f; else -> 0f }
    fun level(ctx: Context) = ctx.getSharedPreferences("controls", Context.MODE_PRIVATE).getInt("matte", 0).coerceIn(0, 2)
    fun setLevel(ctx: Context, l: Int) = ctx.getSharedPreferences("controls", Context.MODE_PRIVATE).edit().putInt("matte", l).apply()
}

/** Media3 effect that runs a look on every frame, for preview (ExoPlayer) and export (Transformer). */
class LookEffect(
    private val look: Look, private val sky: Boolean = false, private val frame: SkyFrame = SkyFrame.UPRIGHT,
    private val matte: Float = 0f,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = LookShaderProgram(look, sky, frame, useHdr, matte)
    override fun isNoOp(inputWidth: Int, inputHeight: Int) = look == Look.NATURAL && !sky && matte <= 0f
}

private class LookShaderProgram(
    private val look: Look, private val sky: Boolean, private val frame: SkyFrame, private val hdr: Boolean, private val matte: Float,
) :
    BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ hdr, /* texturePoolCapacity= */ 1) {

    private val program = GlProgram(LookShader.VERTEX, LookShader.FRAGMENT).apply {
        setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    private var texel = floatArrayOf(0f, 0f)
    private var scale = 1f
    private var w = 1; private var h = 1

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        w = inputWidth; h = inputHeight
        texel = floatArrayOf(1f / inputWidth, 1f / inputHeight)
        scale = minOf(inputWidth, inputHeight) / 1080f   // softening radius follows the resolution
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        program.use()
        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        program.setIntUniform("uLook", look.ordinal)
        program.setIntUniform("uHdr", if (hdr) 1 else 0)
        program.setIntUniform("uSky", if (sky) 1 else 0)
        program.setFloatsUniform("uTexel", texel)
        program.setFloatUniform("uScale", scale)
        program.setFloatsUniform("uUp", frame.up(w, h))
        program.setFloatUniform("uMatte", matte)
        program.setFloatUniform("uAspect", w.toFloat() / h)
        program.setFloatsUniform("uRegion", floatArrayOf(0f, 0f, 1f, 1f))
        program.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    override fun release() {
        super.release()
        program.delete()
    }
}

/** The look shader, shared by video ([LookEffect]) and photos ([PhotoGrader]). */
object LookShader {
        const val VERTEX = """#version 300 es
in vec4 aFramePosition;
out vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

        // HDR frames arrive as display light; they're turned into scene light with 0.18 = mid
        // grey, given the look, and turned back. SDR frames are treated as gamma 2.4 values.
        const val FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uTexSampler;
uniform int uLook;
uniform int uHdr;
uniform int uSky;
uniform vec2 uTexel;
uniform float uScale;
uniform vec2 uUp;
uniform float uMatte;    // matte border density, 0 = off
uniform float uAspect;   // whole frame's width / height
uniform vec4 uRegion;    // this pass's part of the whole frame (photos go through in strips)
in vec2 vTexSamplingCoord;
out vec4 outColor;

const float A = 0.17883277;
const float B = 0.28466892;
const float C = 0.55991073;
const float GREY = 0.38 * 0.38 / 3.0;

float hlgToLin(float e) { e = clamp(e, 0.0, 1.0); return e <= 0.5 ? e * e / 3.0 : (exp((e - C) / A) + B) / 12.0; }
float linToHlg(float l) { l = max(l, 0.0); return clamp(l <= 1.0 / 12.0 ? sqrt(3.0 * l) : A * log(12.0 * l - B) + C, 0.0, 1.0); }
vec3 hlgToLin3(vec3 e) { return vec3(hlgToLin(e.r), hlgToLin(e.g), hlgToLin(e.b)); }
vec3 linToHlg3(vec3 l) { return vec3(linToHlg(l.r), linToHlg(l.g), linToHlg(l.b)); }

float luma(vec3 x) { return dot(x, vec3(0.2627, 0.6780, 0.0593)); }
float stops(float y) { return log2(max(y, 1e-6) / 0.18); }

vec3 contrast(vec3 x, float k) {
  float y = luma(x);
  if (y <= 1e-6) return x;
  return x * (0.18 * exp2(stops(y) * k) / y);
}
vec3 shoulder(vec3 x, float knee, float range) {
  float y = luma(x); float s = stops(y);
  if (s <= knee) return x;
  float d = s - knee;
  return x * (exp2(knee + d / (1.0 + d / range)) * 0.18 / y);
}
vec3 saturate3(vec3 x, float k) { float y = luma(x); return vec3(y) + (x - vec3(y)) * k; }
vec3 vibrance(vec3 x, float k) {
  float mx = max(x.r, max(x.g, x.b)); float mn = min(x.r, min(x.g, x.b));
  float s = mx > 1e-6 ? (mx - mn) / mx : 0.0;
  return saturate3(x, 1.0 + k * (1.0 - s));
}

// Modelled on a real glass grad: a 0.6 ND (2 stops) with a pale sky-blue dye, i.e. a plain
// multiply of the light in scene-linear, the same on clouds, trees and sky (no masks), just
// as a filter in front of the lens works. Values match Looks.swift's skyFilter.
const vec3 SKY_GRAD = vec3(0.25 * 0.86, 0.25 * 0.95, 0.25 * 1.10);
vec3 skyFilter(vec3 x) {
  return x * SKY_GRAD;
}

vec3 applyLook(vec3 x) {
  if (uLook == 1) {          // Crisp
    x = contrast(x, 1.14); x = vibrance(x, 0.16); x = saturate3(x, 1.03);
  } else if (uLook == 2) {   // Film
    x = contrast(x, 1.06); x = shoulder(x, 1.2, 3.0);
    float s = stops(luma(x));
    float sh = clamp((-1.5 - s) / 3.0, 0.0, 1.0);
    float mid = clamp(1.0 - abs(s) / 3.0, 0.0, 1.0);
    x *= vec3(1.0 + 0.035 * mid - 0.02 * sh, 1.0 + 0.01 * mid + 0.012 * sh, 1.0 - 0.045 * mid + 0.045 * sh);
    float skin = max(0.0, min(x.r - x.g, x.g - x.b));
    x.g += 0.07 * skin;
    x.r += 0.12 * max(0.0, x.g - max(x.r, x.b));
    float hl = clamp((s - 1.5) / 3.0, 0.0, 1.0);
    x = saturate3(x, 1.08 - 0.18 * hl);   // rich colour; only the brightest highlights thin out
  } else if (uLook == 3) {   // Polaroid '80s
    x = contrast(x, 0.85); x = shoulder(x, 1.0, 1.6);
    vec3 o = x;   // instant-film dyes: blue skies go cyan, greens olive, reds orange
    x.g += 0.35 * max(0.0, o.b - max(o.r, o.g));
    x.r += 0.25 * max(0.0, o.g - max(o.r, o.b));
    x.g += 0.10 * max(0.0, o.r - max(o.g, o.b));
    float s = stops(luma(x));
    float hl = clamp((s + 1.0) / 3.0, 0.0, 1.0);
    float sh = clamp((-0.5 - s) / 3.0, 0.0, 1.0);
    x *= vec3(1.10 + 0.06 * hl - 0.14 * sh, 1.02 + 0.05 * hl + 0.03 * sh, 0.80 - 0.10 * hl + 0.16 * sh);
    x = saturate3(x, 0.78);
    x = x * 0.88 + vec3(0.014, 0.022, 0.024);
  }
  return max(x, vec3(0.0));
}

// Graduated sky, shaped like a very soft-edge grad filter: full density over the top 15%,
// a long smooth transition through the middle, clear glass over the bottom 15%. At full
// density the dye is 75% opaque (25% see-through), so the top sits about 1.2 stops down.
// Matte border: darkening that follows the frame's edges with softly rounded corners and the
// same width on every side (a fraction of the short side), fading to nothing well inside.
float matteShade(vec2 g) {
  vec2 e = (0.5 - abs(g - 0.5)) * (uAspect >= 1.0 ? vec2(uAspect, 1.0) : vec2(1.0, 1.0 / uAspect));
  float k = 0.07;
  float d = -k * log(exp(-e.x / k) + exp(-e.y / k));    // soft minimum: rounded corners
  return 1.0 - uMatte * (1.0 - smoothstep(0.0, 0.38, d));
}

vec3 grade(vec3 x) {
  vec2 gpos = uRegion.xy + vTexSamplingCoord * uRegion.zw;   // position in the whole frame
  vec3 g = applyLook(x);
  if (uSky == 1) {
    float t = dot(gpos - 0.5, uUp) + 0.5;   // 0 at the bottom, 1 at the top
    float amt = 0.75 * smoothstep(0.15, 0.85, t);
    if (amt > 0.001) g = mix(g, applyLook(skyFilter(x)), amt);
  }
  if (uMatte > 0.0) g *= matteShade(gpos);
  return g;
}

// Film texture: takes the edge off phone sharpening (a soft Gaussian mixed back in, not a
// blur) and adds a faint glow round highlights. Same recipe as Looks.swift's filmTexture.
float glowKey(vec3 v) {
  float y = luma(max(v, vec3(0.0)));
  if (uHdr == 1) y = pow(y, 0.42);    // display light to a signal-like scale
  return smoothstep(0.70, 1.0, y);
}
vec4 filmTexture(vec2 uv, vec4 c) {
  float sig = 1.5 * uScale;
  vec3 acc = c.rgb; float wsum = 1.0;
  vec3 glow = vec3(0.0);
  for (int k = 0; k < 8; k++) {
    float a = float(k) * 0.78539816;
    vec2 d = vec2(cos(a), sin(a)) * uTexel;
    vec3 s1 = texture(uTexSampler, uv + d * sig).rgb;
    vec3 s2 = texture(uTexSampler, uv + d * sig * 2.0).rgb;
    vec3 s3 = texture(uTexSampler, uv + d * sig * 4.0).rgb;
    acc += s1 * 0.607 + s2 * 0.135; wsum += 0.742;
    glow += s3 * glowKey(s3);
  }
  vec3 soft = mix(c.rgb, acc / wsum, 0.75);
  return vec4(soft + glow / 8.0 * 0.05, c.a);
}

void main() {
  vec4 c = texture(uTexSampler, vTexSamplingCoord);
  if (uLook == 2) c = filmTexture(vTexSamplingCoord, c);
  vec3 o;
  if (uHdr == 1) {
    // Media3 gives display light (HLG with its 1.2 system gamma applied, 1.0 = peak).
    // Undo that gamma to get scene light, run the look, then put it back.
    vec3 d = max(c.rgb, vec3(0.0));
    float yd = max(luma(d), 1e-6);
    vec3 scene = d * (pow(yd, 1.0 / 1.2) / yd);
    vec3 x = scene * (0.18 / GREY);
    vec3 so = grade(x) * GREY / 0.18;
    float ys = max(luma(so), 1e-6);
    o = so * pow(ys, 0.2);
  } else {
    vec3 x = pow(clamp(c.rgb, 0.0, 1.0), vec3(2.4));
    o = pow(clamp(grade(x), 0.0, 1.0), vec3(1.0 / 2.4));
  }
  outColor = vec4(o, c.a);
}
"""
}
