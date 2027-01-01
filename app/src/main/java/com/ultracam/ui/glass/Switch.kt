package com.ultracam.ui.glass

import android.graphics.RuntimeShader
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.unit.dp
import com.ultracam.ui.EDGE
import com.ultracam.ui.Hand
import com.ultracam.ui.bend

/** From one end to the other. */
internal val SWITCH_RUN = 17.dp

/** The switch of iOS 27: a long white knob that swells and turns into clear glass as it is [lifted] by a finger, the same as [drop]. [at] goes from 0, off, to 1. */
@Composable
internal fun SwitchFace(at: () -> Float, lifted: () -> Float) {
    val shader = remember { RuntimeShader(SWITCH) }
    Spacer(Modifier.size(52.dp, 24.dp).drawBehind {
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("run", SWITCH_RUN.toPx())
        shader.setFloatUniform("dp", 1.dp.toPx())
        shader.setFloatUniform("at", at())
        shader.setFloatUniform("lifted", lifted())
        val bend = bend(size.height, size)
        shader.setFloatUniform("pill", bend.wide / bend.high, bend.power)
        shader.setFloatUniform("chosen", Hand.red, Hand.green, Hand.blue)
        // The glass is larger than what it slides on.
        val room = 8.dp.toPx()
        drawRect(ShaderBrush(shader), Offset(-room, -room), Size(size.width + 2 * room, size.height + 2 * room))
    })
}

private const val SWITCH = """
    uniform float2 size;
    uniform float run;
    uniform float dp;
    uniform float at;
    uniform float lifted;
    uniform float3 chosen;
    uniform float2 pill;
    $EDGE
    float rim(float2 p, float2 extent) { return edge(p, extent, float3(pill.x * extent.y, extent.y, pill.y)); }

    half4 track(float2 p) {
        float cover = clamp(0.5 - rim(p - size / 2, size / 2), 0, 1);
        float on = clamp(at, 0, 1);
        return half4(half3(mix(float3(1), chosen, on)), 1) * mix(0.24, 1, on) * cover;
    }

    half4 main(float2 p) {
        float up = clamp(lifted, 0, 1);
        float2 extent = float2(size.x - run - 4 * dp, size.y - 4 * dp) / 2;
        float2 middle = float2(2 * dp + extent.x + run * at, size.y / 2);
        extent *= 1 + 0.38 * lifted;
        float2 q = p - middle;
        float d = rim(q, extent);
        float cover = clamp(0.5 - d, 0, 1);
        half4 below = track(p);
        float shade = mix(0.16, 0.28, up) * exp(-max(rim(q - float2(0, dp), extent), 0) / (2.5 * dp));
        below = half4(below.rgb * (1 - shade), below.a + shade * (1 - below.a));
        if (cover <= 0) return below;

        float2 x = float2(1, 0), y = float2(0, 1);
        float2 away = normalize(float2(rim(q + x, extent) - rim(q - x, extent), rim(q + y, extent) - rim(q - y, extent)) + 0.00001);
        float bezel = 0.95 * extent.y;
        float steep = pow(clamp(1 + d / bezel, 0, 1), 3);
        float2 bend = away * bezel * steep / sqrt(1.6 - 0.9 * steep * steep);
        float2 from = middle + q / 1.12;
        half4 c = track(from - bend);
        c = half4(track(from - bend * 0.94).r, c.g, track(from - bend * 1.06).b, c.a) * smoothstep(0, -3 * dp, d);
        c += 0.1 * (1 - c.a);
        float line = (d + 0.4 * dp) / (0.42 * dp);
        half light = (0.5 * exp(-line * line) + 0.16 * exp(d / (2.7 * dp))) * (0.25 + 0.75 * away.y * away.y);
        c = c * (1 - light) + half4(light);
        return mix(below, mix(half4(1), c, up), cover);
    }
"""
