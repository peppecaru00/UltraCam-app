package com.ultracam.look

import android.content.res.Resources
import android.graphics.BitmapShader
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.DataSpace
import com.ultracam.Aid
import com.ultracam.Curve
import com.ultracam.LOOK_REC709
import com.ultracam.SHADED_AIDS
import com.ultracam.camera.BRIGHTEST
import com.ultracam.camera.CONTRAST
import com.ultracam.camera.Matrix
import com.ultracam.camera.SHOULDER
import com.ultracam.camera.code
import com.ultracam.camera.light
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow

private val BT2020_TO_REC709 = Matrix(doubleArrayOf(1.660491, -0.587641, -0.072850, -0.124550, 1.132900, -0.008349, -0.018151, -0.100579, 1.118730))
/** ALEXA Wide Gamut 3, from ARRI's "ALEXA LogC Curve - Usage in VFX" (2017). */
private val AWG3_TO_REC709 = Matrix(doubleArrayOf(1.617523, -0.537287, -0.080237, -0.070573, 1.334613, -0.264040, -0.021102, -0.226954, 1.248056))

/** From a clip's own light to that of a Rec.709 screen. */
internal fun toRec709(log: Curve?) = if (log == Curve.LOGC3) AWG3_TO_REC709 else BT2020_TO_REC709

/** What false colour paints, as 0xRRGGBB from dark to bright: two kinds of dark, middle grey, skin, close to white, and lost. */
internal val BAND_COLOURS = listOf(0x732699, 0x1A4DD9, 0x33B340, 0xF28CA6, 0xFFE61A, 0xE60D0D)

/** In stops above middle grey: below the first two it is dark, then middle grey and skin begin and end. In a picture without log they are shares of white. */
internal val BANDS = floatArrayOf(-6f, -5f, -1 / 3f, 1 / 3f, 2 / 3f, 4 / 3f)
private val FLAT_BANDS = floatArrayOf(0.025f, 0.04f, 0.38f, 0.42f, 0.52f, 0.56f)

/** From so many stops below white it is close to white. */
internal const val CLOSE = 1 / 3f

/** How bright [code] is in a log picture, in stops above middle grey. */
internal fun Curve.stops(code: Double) = log2(light(code) / 0.18)

/**
 * Puts a look and aids on a TextureView's picture. For the main thread. A new combination costs a few milliseconds, the
 * last one is kept, so calling this again with the same values is free.
 */
class Shading(private val luts: Luts) {
    private var last: Pair<List<Any?>, RuntimeShader?> = emptyList<Any?>() to null
    private var effect: RenderEffect? = null
    private var white = 1f
    private var gain = 1f

    /**
     * Null when nothing changes. [look] is as in CameraSettings; the name of a LUT that is gone or made for another curve counts as LOOK_NONE.
     * A picture that isn't log, with [curve] null or REC709, gets no look; in REC709 it can still be made brighter. [clipCode]: see LensCaps. [dataSpace] is what
     * SurfaceTexture.getDataSpace() tells about the viewfinder's picture once it has one; for clips it isn't needed.
     */
    fun effect(
        look: String, curve: Curve?, aids: Set<Aid>, source: Source, clipCode: Float = 1f, dataSpace: Int = DataSpace.DATASPACE_UNKNOWN,
    ): RenderEffect? {
        val drawn = aids intersect SHADED_AIDS
        val log = curve.takeIf { it != Curve.REC709 }
        // False colour takes the place of the look.
        val looks = log != null && Aid.FALSE_COLOUR !in drawn
        val lut = log?.takeIf { looks }?.let { luts.load(look, it) }
        val rec709 = looks && look == LOOK_REC709
        val wanted = listOf(rec709, lut, curve, drawn, source, dataSpace)
        if (wanted != last.first || clipCode != white) {
            if (wanted != last.first) last = wanted to if (!rec709 && lut == null && drawn.isEmpty() && curve != Curve.REC709) null else create(rec709, lut, curve, drawn, source, dataSpace)
            white = clipCode
            last.second?.let {
                // Rounding to 8 bits may leave the brightest value one code lower.
                it.setFloatUniform("full", if (log != null) clipCode - 1.5f / 255 else 0.99f)
                it.setFloatUniform("nearlyFull", if (log != null) log.code(log.light(clipCode.toDouble()) / 2f.pow(CLOSE)).toFloat() else 0.97f)
            }
            show()
        }
        return effect
    }

    /** Makes the picture so many times brighter from now on. Null when nothing changes. */
    fun brighten(by: Float): RenderEffect? {
        if (abs(by / gain - 1) < 0.005f) return null
        gain = by
        show()
        return effect
    }

    private fun show() {
        effect = last.second?.let {
            it.setFloatUniform("gain", gain)
            RenderEffect.createRuntimeShaderEffect(it, "picture")
        }
    }

    private fun create(rec709: Boolean, lut: Lut?, curve: Curve?, aids: Set<Aid>, source: Source, dataSpace: Int): RuntimeShader {
        val log = curve.takeIf { it != Curve.REC709 }
        val clip = source != Source.VIEWFINDER
        // Android takes a log clip for BT.2020 with the transfer function of sRGB. It converts a picture only when it knows
        // both, so one in BT.601 stays as it is.
        // shortcut: Display P3 and plain gamma would be converted too but aren't undone, add them when a camera uses them.
        val standard = if (source == Source.CLIP) DataSpace.STANDARD_BT2020 else DataSpace.getStandard(dataSpace)
        val transfer = if (source == Source.CLIP) DataSpace.TRANSFER_SRGB else DataSpace.getTransfer(dataSpace)
        val video = transfer == DataSpace.TRANSFER_SMPTE_170M
        val choices = mapOf(
            "WIDE" to (standard == DataSpace.STANDARD_BT2020 && (video || transfer == DataSpace.TRANSFER_SRGB)),
            "VIDEO" to (video && (standard == DataSpace.STANDARD_BT2020 || standard == DataSpace.STANDARD_BT709)),
            "LOG" to (log != null), "LOGC3" to (log == Curve.LOGC3), "FLAT" to (curve == Curve.REC709), "CLIP" to clip,
            "REC709" to rec709, "LUT" to (lut != null),
            "PEAKING" to (Aid.PEAKING in aids), "FALSE_COLOUR" to (Aid.FALSE_COLOUR in aids),
        )
        val toRec709 = toRec709(log)
        val shader = RuntimeShader(
            choices.entries.joinToString("") { (name, on) -> "const bool $name = $on;\n" } +
                "const float3x3 TO_REC709 = ${toRec709.agsl()};\nconst float3x3 FROM_REC709 = ${toRec709.inverse().agsl()};\n" + SHADER,
        )
        shader.setFloatUniform("bands", if (log != null) BANDS else FLAT_BANDS)
        shader.setFloatUniform("colours", BAND_COLOURS.flatMap { c -> listOf(16, 8, 0).map { (c shr it and 255) / 255f } }.toFloatArray())
        shader.setFloatUniform("pixel", Resources.getSystem().displayMetrics.density / 3)
        if (lut != null) {
            shader.setInputBuffer("table", BitmapShader(lut.entries, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { filterMode = BitmapShader.FILTER_MODE_NEAREST })
            for ((name, scale) in listOf("shaper" to lut.shaper, "grid" to lut.grid)) {
                shader.setFloatUniform("${name}Size", scale.size.toFloat())
                shader.setFloatUniform("${name}From", scale.from)
                shader.setFloatUniform("${name}To", scale.to)
            }
        }
        return shader
    }
}

/** For multiplying a colour from the left, which takes a matrix row by row. */
private fun Matrix.agsl() = (0..8).joinToString(prefix = "float3x3(", postfix = ")") { "%.7f".format(Locale.ROOT, this[it / 3, it % 3]) }

private const val SHADER = """
uniform shader picture;
uniform shader table;
uniform float shaperSize;
uniform float3 shaperFrom;
uniform float3 shaperTo;
uniform float gridSize;
uniform float3 gridFrom;
uniform float3 gridTo;
uniform float full;
uniform float nearlyFull;
uniform float bands[6];
uniform float3 colours[6];
uniform float pixel;
uniform float gain;

const float3x3 TO_BT2020 = float3x3(0.627404, 0.329283, 0.043313, 0.069097, 0.919540, 0.011362, 0.016391, 0.088013, 0.895595);

// Android has already turned the picture into the screen's colours. Back to the code values it had before:
float3 codeOfShown(float3 shown) {
    if (!WIDE && !VIDEO) return shown;
    float3 light = toLinearSrgb(shown);
    if (WIDE) light = light * TO_BT2020;
    if (!VIDEO) return fromLinearSrgb(light);
    return mix(light * 4.5, (pow(max(light, 0), float3(0.45)) - 0.0903276) / 0.909672, step(0.018054, light));
}

// Curve.light() and Curve.code() of Curves.kt.
float3 lightOf(float3 code) {
    if (LOGC3) return mix((code - 0.092809) / 5.367655, (exp2((code - 0.385537) / 0.0744116) - 0.052272) / 5.555556, step(0.149658, code));
    return mix(sqrt(code / 47.28711236) - 0.05641088, exp2((code - 0.69336945) / 0.08550479) - 0.00964052, step(0.18418888, code));
}

float3 codeOf(float3 light) {
    float3 above = max(light, 0);
    float3 low = max(light + 0.05641088, 0);
    return clamp(LOGC3
        ? mix(5.367655 * light + 0.092809, 0.0744116 * log2(5.555556 * above + 0.052272) + 0.385537, step(0.010591, light))
        : mix(47.28711236 * low * low, max(0.08550479 * log2(above + 0.00964052) + 0.69336945, 0.18418888), step(0.006, light)), 0, 1);
}

// rec709() of Rec709.kt.
float3 rec709(float3 light) {
    float3 bent = pow(clamp(light, 0, $BRIGHTEST), float3($CONTRAST));
    float top = pow($BRIGHTEST, $CONTRAST);
    return pow(bent / (bent + $SHOULDER) * (top + $SHOULDER) / top, float3(1 / 2.4));
}

float3 lightOfRec709(float3 code) {
    float top = pow($BRIGHTEST, $CONTRAST);
    float3 rolled = pow(code, float3(2.4)) * top / (top + $SHOULDER);
    return pow($SHOULDER * rolled / (1 - rolled), float3(1 / $CONTRAST));
}

float3 entry(float i) {
    return table.eval(float2(mod(i, $LUT_WIDTH), floor(i / $LUT_WIDTH)) + 0.5).rgb;
}

float3 lut(float3 c) {
    if (shaperSize > 0) {
        float3 place = clamp((c - shaperFrom) / (shaperTo - shaperFrom), 0, 1) * (shaperSize - 1);
        float3 below = min(floor(place), shaperSize - 2);
        c = mix(float3(entry(below.r).r, entry(below.g).g, entry(below.b).b),
                float3(entry(below.r + 1).r, entry(below.g + 1).g, entry(below.b + 1).b), place - below);
    }
    if (gridSize > 0) {
        float3 place = clamp((c - gridFrom) / (gridTo - gridFrom), 0, 1) * (gridSize - 1);
        float3 below = min(floor(place), gridSize - 2);
        // Tetrahedral: from the darkest corner of the cell to the brightest, along the channel that has the furthest to go first.
        float3 f = place - below;
        float3 first = f.r >= f.g && f.r >= f.b ? float3(1, 0, 0) : f.g >= f.b ? float3(0, 1, 0) : float3(0, 0, 1);
        float3 last = f.b <= f.r && f.b <= f.g ? float3(0, 0, 1) : f.g <= f.r ? float3(0, 1, 0) : float3(1, 0, 0);
        float high = dot(f, first);
        float low = dot(f, last);
        float middle = f.r + f.g + f.b - high - low;
        float3 steps = float3(1, gridSize, gridSize * gridSize);
        float corner = shaperSize + dot(below, steps);
        c = entry(corner) * (1 - high) + entry(corner + dot(first, steps)) * (high - middle)
            + entry(corner + dot(1 - last, steps)) * (middle - low) + entry(corner + dot(float3(1), steps)) * low;
    }
    return c;
}

// The bands of ARRI's cameras: middle grey is green, skin pink, what is about to be lost purple or blue and yellow or red.
float3 falseColour(float3 code) {
    float top = max(code.r, max(code.g, code.b));
    float low = min(code.r, min(code.g, code.b));
    // A log picture is lost where it is flat, and that is always white. The blue of a clear sky gets as high long before.
    if (LOG ? low >= full && top - low < 3.5 / 255 : top >= full) return colours[5];
    if ((LOG ? low : top) >= nearlyFull) return colours[4];
    float grey = dot(code, float3(0.2126, 0.7152, 0.0722));
    float level = grey;
    if (LOG) {
        float3 light = lightOf(code);
        if (CLIP) light = light * TO_REC709;
        // Stops above middle grey.
        level = log2(max(dot(light, float3(0.2126, 0.7152, 0.0722)), 0.00001) / 0.18);
    }
    if (level < bands[0]) return colours[0];
    if (level < bands[1]) return colours[1];
    if (level >= bands[2] && level <= bands[3]) return colours[2];
    if (level >= bands[4] && level <= bands[5]) return colours[3];
    return float3(grey);
}

float grey(float2 at, inout float inside) {
    float4 c = picture.eval(at);
    inside = min(inside, c.a);
    return dot(c.rgb, float3(0.25, 0.5, 0.25));
}

float3 row(float2 at, float2 along, inout float inside) {
    return float3(grey(at - along, inside), grey(at, inside), grey(at + along, inside));
}

// Sharp is where brightness changes within a pixel or two and three rows across the edge agree on it, which noise doesn't.
bool sharp(float2 at) {
    float inside = 1;
    float4 x = float4(1, 0, 1, 1) * pixel;
    float4 y = float4(0, 1, 1, -1) * pixel;
    float4 change;
    for (int i = 0; i < 4; i++) change[i] = grey(at + float2(x[i], y[i]), inside) - grey(at - float2(x[i], y[i]), inside);
    change *= change;
    float angle = atan((change.z - change.w) / 2, change.x - change.y + 0.0000001) / 2;
    float2 across = float2(cos(angle), sin(angle)) * pixel;
    float2 along = float2(-across.y, across.x) * 2;

    float3 a = row(at - across * 3, along, inside);
    float3 b = row(at - across, along, inside);
    float3 c = row(at, along, inside);
    float3 d = row(at + across, along, inside);
    float3 e = row(at + across * 3, along, inside);
    const float3 MEAN = float3(1 / 3.0);
    float3 noise = (a - dot(a, MEAN)) * (a - dot(a, MEAN)) + (b - dot(b, MEAN)) * (b - dot(b, MEAN)) + (c - dot(c, MEAN)) * (c - dot(c, MEAN))
        + (d - dot(d, MEAN)) * (d - dot(d, MEAN)) + (e - dot(e, MEAN)) * (e - dot(e, MEAN));
    float slope = abs(dot(d - b, MEAN)) / 2;
    // How much a stop changes the code, in a log curve the same everywhere.
    float stop = LOGC3 ? 0.0744 : LOG ? 0.0855 : 0.315 * (dot(c, MEAN) + 0.05);
    // Out of focus, the brightness change goes on further out. Next to the edge it bends, which keeps the line thin.
    return inside == 1 && slope > 0.1 * stop && slope * slope > 4 * dot(noise, float3(0.1))
        && slope > 0.3 * abs(dot(e - a, MEAN)) && abs(dot(b + d - 2 * c, MEAN)) < 2 * slope;
}

half4 main(float2 at) {
    float3 shown = picture.eval(at).rgb;
    float3 code = codeOfShown(shown);
    float3 result = shown;
    if (FALSE_COLOUR) result = falseColour(code);
    if (FLAT) result = rec709(lightOfRec709(code) * gain);
    if (REC709) {
        float3 light = lightOf(code) * gain;
        result = rec709(CLIP ? light * TO_REC709 : light);
    }
    // The LUT gets what it would get in the clip, also from the viewfinder with its other primaries.
    if (LUT) result = lut(CLIP ? code : codeOf(lightOf(code) * gain * FROM_REC709));
    if (PEAKING && sharp(at)) result = float3(0, 1, 0);
    return half4(half3(result), 1);
}
"""
