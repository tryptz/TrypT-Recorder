@file:OptIn(UnstableApi::class)

package tf.monochrome.recorder.editor.export

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt
import tf.monochrome.recorder.editor.model.SpectrumShape

/**
 * The music visualizer over the whole picture: see [Visualizers] for the
 * rules, [Spectrum] for what it hears and [VISUALIZER_FRAGMENT_SHADER] for
 * how it is drawn. Without a [spectrum] (the preview, before the song has
 * been measured) everything is drawn as if in silence.
 */
class MusicVisualizer(
    private val look: PlannedVisualizer,
    private val spectrum: SpectrumTimeline?,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        MusicVisualizerProgram(useHdr, look, spectrum)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

private class MusicVisualizerProgram(
    useHdr: Boolean,
    private val look: PlannedVisualizer,
    spectrum: SpectrumTimeline?,
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ useHdr, /* texturePoolCapacity= */ 1) {

    private val program: GlProgram = try {
        // HDR frames arrive in linear light; the visualizer is drawn over a gamma-encoded copy.
        val fragment = if (useHdr) {
            VISUALIZER_FRAGMENT_SHADER.replaceFirst("\n", "\n#define LINEAR_INPUT\n")
        } else {
            VISUALIZER_FRAGMENT_SHADER
        }
        GlProgram(GRAIN_VERTEX_SHADER, fragment)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    private val reader = spectrum?.let { SpectrumReader(it, look) }
    private val bands: ByteBuffer = ByteBuffer.allocateDirect(SpectrumReader.DISPLAY).order(ByteOrder.nativeOrder())
    private val spectrumTexture: Int
    private val comets = FloatArray(Comets.MAX * Comets.STRIDE)
    private var width = 1
    private var height = 1

    init {
        program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        val identity = GlUtil.create4x4IdentityMatrix()
        program.setFloatsUniform("uTransformationMatrix", identity)
        program.setFloatsUniform("uTexTransformationMatrix", identity)
        // One row of DISPLAY bytes, a multiple of 4: GL's default unpack alignment
        // fits it, so the context's state, shared with Media3, is left as it is.
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        spectrumTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spectrumTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        bands.position(0)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, SpectrumReader.DISPLAY, 1, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bands,
        )
        set("uShape", look.shape.ordinal.toFloat())
        set("uFilled", if (look.filled) 1f else 0f)
        set("uMirror", if (look.mirror) 1f else 0f)
        set("uColour", floatArrayOf(
            (look.color shr 16 and 0xFF) / 255f,
            (look.color shr 8 and 0xFF) / 255f,
            (look.color and 0xFF) / 255f,
        ))
        set("uGlow", look.glow)
        set("uDream", look.dream)
        set("uVignette", look.vignette)
        set("uParticles", look.particles)
        set("uEdgeFringe", EDGE_FRINGE * look.fringe)
        set("uDreamRadius", DREAM_RADIUS_MIN + DREAM_RADIUS_RANGE * look.dream)
    }

    private fun set(name: String, value: Float) = program.setFloatsUniformIfPresent(name, floatArrayOf(value))

    private fun set(name: String, value: FloatArray) = program.setFloatsUniformIfPresent(name, value)

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        val w = inputWidth.toFloat()
        val h = inputHeight.toFloat()
        val short = min(w, h)
        set("uRes", floatArrayOf(w, h))
        // The spectrum in this frame's pixels, y up as GL counts it.
        val cx = look.x * w
        val cy = (1f - look.y) * h
        val weight = (Visualizers.lineWeight(look.thickness) * short).coerceAtLeast(1f)
        val size = if (look.shape == SpectrumShape.CIRCLE) look.size * short else look.size * w
        val reach = look.height * short
        val glowRadius = short * (GLOW_RADIUS_MIN + GLOW_RADIUS_RANGE * look.glow)
        val fringe = short * SPECTRUM_FRINGE * look.fringe
        val bars = Visualizers.bars(look.size)
        set("uCentre", floatArrayOf(cx, cy))
        set("uSize", size)
        set("uHeight", reach)
        set("uWeight", weight)
        set("uBars", bars.toFloat())
        set("uBarFill", 0.2f + 0.75f * look.thickness)
        set("uGlowRadius", glowRadius)
        set("uFringe", fringe)
        // Nothing of the spectrum or its glow reaches past these, so the rest of the frame skips it.
        val margin = 5f * glowRadius + fringe + weight + 2f
        val bounds = when (look.shape) {
            SpectrumShape.CIRCLE -> {
                val r = size / 2f + reach + margin
                floatArrayOf(cx - r, cy - r, cx + r, cy + r)
            }
            SpectrumShape.NONE -> floatArrayOf(1f, 1f, -1f, -1f)
            else -> floatArrayOf(cx - size / 2f - margin, cy - margin, cx + size / 2f + margin, cy + reach + margin)
        }
        set("uBounds", bounds)
        set("uHeadRadius", short * COMET_HEAD)
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val seconds = presentationTimeUs / 1_000_000.0
            var bass = 0f
            var level = 0f
            var travel = 0f
            bands.position(0)
            if (reader != null) {
                reader.read(presentationTimeUs)
                for (v in reader.display) bands.put((v * 255f).roundToInt().coerceIn(0, 255).toByte())
                bass = reader.bass
                level = reader.level
                travel = reader.travel
            } else {
                repeat(SpectrumReader.DISPLAY) { bands.put(0) }
            }
            bands.position(0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spectrumTexture)
                GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, SpectrumReader.DISPLAY, 1,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bands,
            )

            val w = width.toFloat()
            val h = height.toFloat()
            val short = min(w, h)
            val zoom = Visualizers.coverZoom(look.shake) * Visualizers.zoom(look.bounce, bass)
            val (sx, sy) = Visualizers.shake(look.shake, bass, seconds)
            Comets.at(seconds, look.comets, w / h, comets)

            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
            program.setSamplerTexIdUniform("uSpectrum", spectrumTexture, /* texUnitIndex= */ 1)
            set("uZoom", zoom)
            set("uShift", floatArrayOf(sx * short / w, sy * short / h))
            set("uTime", (seconds % TIME_WRAP_S).toFloat())
            set("uLevel", level)
            // Specks rise steadily, and faster while the music is loud: shares of the short side.
            set("uDrift", ((seconds * DRIFT_STEADY + travel * DRIFT_MUSIC) % DRIFT_WRAP).toFloat())
            for (i in 0 until Comets.MAX) {
                val o = i * Comets.STRIDE
                // To this frame's pixels, y up.
                set("uCometA$i", floatArrayOf(comets[o] * w, (1f - comets[o + 1]) * h, comets[o + 2], -comets[o + 3]))
                set("uCometB$i", floatArrayOf(comets[o + 4] * short, comets[o + 5], 0f, 0f))
            }
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            GLES20.glDeleteTextures(1, intArrayOf(spectrumTexture), 0)
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        /** Red and blue apart at the picture's corners, at full fringe: a share of the frame. */
        const val EDGE_FRINGE = 0.025f
        /** Red and blue apart on the spectrum at full fringe: a share of the short side. */
        const val SPECTRUM_FRINGE = 0.004f
        const val GLOW_RADIUS_MIN = 0.003f
        const val GLOW_RADIUS_RANGE = 0.008f
        const val DREAM_RADIUS_MIN = 0.006f
        const val DREAM_RADIUS_RANGE = 0.012f
        const val COMET_HEAD = 0.005f
        const val DRIFT_STEADY = 0.012
        const val DRIFT_MUSIC = 0.05
        /** Wrapped so the shader's floats keep their precision in a long song; the specks repeat by then. */
        const val DRIFT_WRAP = 1000.0
        const val TIME_WRAP_S = 3600.0
    }
}

/**
 * The whole visualizer in one pass, in GLSL ES 1.00 so every phone that runs
 * Media3 runs it. In order:
 *
 *  1. The picture, drawn `uZoom` times larger about the middle and moved by
 *     `uShift` (bounce and shake), with red and blue pulled apart towards
 *     the edges (`uEdgeFringe`).
 *  2. `uDream`: a soft glow from eight taps around each point — the bright
 *     parts bloom, the rest is hazed and its blacks lifted, for the pastel
 *     look of a nightcore picture. Then the corners darkened (`uVignette`).
 *  3. Specks of light in two layers of cells, at most one a cell and kept
 *     inside it, rising by `uDrift`; and up to three comets, a round head
 *     with a tail that thins and fades behind it.
 *  4. The spectrum, only inside `uBounds`: read from the 64-texel `uSpectrum`
 *     with a Catmull-Rom curve between bands, its distance from each point
 *     measured (along the curve's slope, so a steep flank is as thick as a
 *     flat top), drawn over the picture with an anti-aliased edge and a glow
 *     that falls off with that distance. With `uFringe` the red and blue
 *     channels are drawn from the shape moved left and right.
 *
 * The specks' hash is Dave Hoskins' "hash without sine", as in the film grain.
 */
internal const val VISUALIZER_FRAGMENT_SHADER = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform sampler2D uSpectrum;
uniform vec2 uRes;
uniform float uShape;
uniform float uFilled;
uniform float uMirror;
uniform vec2 uCentre;
uniform float uSize;
uniform float uHeight;
uniform float uWeight;
uniform float uBars;
uniform float uBarFill;
uniform vec4 uBounds;
uniform vec3 uColour;
uniform float uGlow;
uniform float uGlowRadius;
uniform float uFringe;
uniform float uZoom;
uniform vec2 uShift;
uniform float uEdgeFringe;
uniform float uDream;
uniform float uDreamRadius;
uniform float uVignette;
uniform float uParticles;
uniform float uDrift;
uniform float uTime;
uniform float uLevel;
uniform float uHeadRadius;
uniform vec4 uCometA0;
uniform vec4 uCometB0;
uniform vec4 uCometA1;
uniform vec4 uCometB1;
uniform vec4 uCometA2;
uniform vec4 uCometB2;
varying vec2 vTexSamplingCoord;

const float BANDS = 64.0;
const float PI = 3.14159265;

vec3 picture(vec2 uv) {
  vec3 c = texture2D(uTexSampler, clamp(uv, 0.0, 1.0)).rgb;
#ifdef LINEAR_INPUT
  c = pow(max(c, 0.0), vec3(1.0 / 2.4));
#endif
  return c;
}

vec2 hash22(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.xx + p3.yz) * p3.zy);
}

float band(float i) {
  return texture2D(uSpectrum, vec2((clamp(i, 0.0, BANDS - 1.0) + 0.5) / BANDS, 0.5)).r;
}

// 0..1 along the spectrum, low to high: a Catmull-Rom curve through the bands.
float spectrum(float u) {
  float x = clamp(u, 0.0, 1.0) * (BANDS - 1.0);
  float i = floor(x);
  float t = x - i;
  float p0 = band(i - 1.0);
  float p1 = band(i);
  float p2 = band(i + 1.0);
  float p3 = band(i + 2.0);
  float v = p1 + 0.5 * t * (p2 - p0 + t * (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3 + t * (3.0 * (p1 - p2) + p3 - p0)));
  return clamp(v, 0.0, 1.0);
}

// How far a pixel is outside the spectrum's shape, in pixels; 0 or less is inside.
float shapeDistance(vec2 px) {
  if (uShape < 0.5) {
    // A line across, rising with each band from its baseline.
    float lx = (px.x - (uCentre.x - 0.5 * uSize)) / uSize;
    float base = length(vec2(max(max(-lx, lx - 1.0), 0.0) * uSize, px.y - uCentre.y)) - 0.5 * uWeight;
    if (lx < 0.0 || lx > 1.0) return base;
    float k = uMirror > 0.5 ? 2.0 : 1.0;
    float u = uMirror > 0.5 ? abs(2.0 * lx - 1.0) : lx;
    float du = k / uSize;
    float top = uCentre.y + spectrum(u) * uHeight;
    float slope = (spectrum(u + du) - spectrum(u - du)) * 0.5 * uHeight;
    float d = abs(px.y - top) * inversesqrt(1.0 + slope * slope) - 0.5 * uWeight;
    if (uFilled > 0.5) d = min(d, max(px.y - top, uCentre.y - px.y));
    return min(d, base);
  }
  if (uShape < 1.5) {
    // Bars standing on the baseline, rounded at both ends.
    float lx = (px.x - (uCentre.x - 0.5 * uSize)) / uSize;
    float slot = uSize / uBars;
    float i = clamp(floor(lx * uBars), 0.0, uBars - 1.0);
    float cx = uCentre.x - 0.5 * uSize + (i + 0.5) * slot;
    float u = (i + 0.5) / uBars;
    if (uMirror > 0.5) u = abs(2.0 * u - 1.0);
    float hw = 0.5 * slot * uBarFill;
    float h = max(spectrum(u) * uHeight, 2.0 * hw);
    vec2 q = abs(vec2(px.x - cx, px.y - (uCentre.y + 0.5 * h))) - vec2(hw, 0.5 * h) + hw;
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - hw;
    if (uFilled < 0.5) d = abs(d + 0.5 * uWeight) - 0.5 * uWeight;
    return d;
  }
  // A ring that swells outwards; mirrored, the bass is at the top.
  vec2 v = px - uCentre;
  float r = length(v);
  float ang = atan(v.x, v.y);
  float u = uMirror > 0.5 ? abs(ang) / PI : ang / (2.0 * PI) + 0.5;
  float du = (uMirror > 0.5 ? 1.0 / PI : 0.5 / PI) / max(r, 1.0);
  float edge = 0.5 * uSize + spectrum(u) * uHeight;
  float slope = (spectrum(u + du) - spectrum(u - du)) * 0.5 * uHeight;
  float d = abs(r - edge) * inversesqrt(1.0 + slope * slope) - 0.5 * uWeight;
  if (uFilled > 0.5) d = min(d, r - edge);
  return d;
}

// A line or bars fade in and out over their first and last few percent.
float endFade(vec2 px) {
  if (uShape > 1.5) return 1.0;
  float lx = (px.x - (uCentre.x - 0.5 * uSize)) / uSize;
  return smoothstep(-0.02, 0.06, lx) * (1.0 - smoothstep(0.94, 1.02, lx));
}

float cover(float d) {
  return clamp(0.5 - d, 0.0, 1.0);
}

vec3 comet(vec2 px, vec4 a, vec4 b) {
  if (b.y <= 0.0) return vec3(0.0);
  vec2 v = px - a.xy;
  float head = exp(-dot(v, v) / (uHeadRadius * uHeadRadius));
  float behind = -dot(v, a.zw);
  float tail = 0.0;
  if (behind > 0.0 && behind < b.x) {
    float t = behind / b.x;
    float across = v.x * a.w - v.y * a.z;
    float w = uHeadRadius * (1.0 - 0.8 * t);
    tail = exp(-(across * across) / (w * w)) * (1.0 - t) * (1.0 - t);
  }
  return (1.5 * head + tail) * b.y * mix(uColour, vec3(1.0), 0.4);
}

void main() {
  vec2 uv = (vTexSamplingCoord - 0.5) / uZoom + 0.5 + uShift;
  vec3 c;
  if (uEdgeFringe > 0.0) {
    vec2 o = (uv - 0.5) * uEdgeFringe;
    c = vec3(picture(uv + o).r, picture(uv).g, picture(uv - o).b);
  } else {
    c = picture(uv);
  }

  if (uDream > 0.0) {
    vec2 r = vec2(uDreamRadius * uRes.y / uRes.x, uDreamRadius);
    vec3 s = picture(uv + r * vec2(1.0, 0.0)) + picture(uv - r * vec2(1.0, 0.0))
        + picture(uv + r * vec2(0.0, 1.0)) + picture(uv - r * vec2(0.0, 1.0))
        + picture(uv + r * vec2(1.4, 1.4)) + picture(uv - r * vec2(1.4, 1.4))
        + picture(uv + r * vec2(1.4, -1.4)) + picture(uv - r * vec2(1.4, -1.4));
    vec3 soft = s * 0.125;
    c = mix(c, soft, 0.2 * uDream);
    c += max(soft - 0.62, 0.0) * 0.9 * uDream;
    c = c * (1.0 - 0.06 * uDream) + 0.05 * uDream;
  }

  float corner = length(vTexSamplingCoord - 0.5) * 1.41421356;
  c *= 1.0 - uVignette * 0.75 * smoothstep(0.3, 1.0, corner);

  vec2 px = gl_FragCoord.xy;
  float shortSide = min(uRes.x, uRes.y);
  if (uParticles > 0.0) {
    vec2 p = px / shortSide;
    for (int l = 0; l < 2; l++) {
      float fl = float(l);
      float cell = 0.075 - 0.025 * fl;
      vec2 g = (p - vec2(0.0, uDrift * (0.6 + 0.5 * fl))) / cell + fl * 17.0;
      vec2 id = floor(g);
      vec2 h = hash22(id);
      if (h.x < 0.2 + 0.5 * uParticles) {
        vec2 at = 0.25 + 0.5 * hash22(id + 31.7);
        at.x += 0.08 * sin(uTime * (0.4 + h.y) + h.x * 6.2831853);
        float dist = length(fract(g) - at) * cell;
        float rad = (0.001 + 0.0018 * h.y) * (1.0 + 0.3 * fl);
        float twinkle = 0.55 + 0.45 * sin(uTime * (1.0 + 2.5 * h.y) + h.x * 40.0);
        c += mix(uColour, vec3(1.0), 0.5) * exp(-dist * dist / (rad * rad)) * twinkle * uParticles * (0.6 + 0.6 * uLevel);
      }
    }
  }

  c += comet(px, uCometA0, uCometB0) + comet(px, uCometA1, uCometB1) + comet(px, uCometA2, uCometB2);

  if (uShape < 2.5 && px.x >= uBounds.x && px.y >= uBounds.y && px.x <= uBounds.z && px.y <= uBounds.w) {
    float fade = endFade(px);
    float d = shapeDistance(px);
    vec3 k = vec3(cover(d));
    if (uFringe > 0.0) {
      k.r = cover(shapeDistance(px - vec2(uFringe, 0.0)));
      k.b = cover(shapeDistance(px + vec2(uFringe, 0.0)));
    }
    k *= fade;
    float glow = uGlow * 0.45 * exp(-max(d, 0.0) / uGlowRadius) * fade;
    c = c * (1.0 - k) + uColour * k;
    c += uColour * glow * (1.0 - k.g);
  }

  c = clamp(c, 0.0, 1.0);
#ifdef LINEAR_INPUT
  c = pow(c, vec3(2.4));
#endif
  gl_FragColor = vec4(c, 1.0);
}
"""
