package com.ultracam.ui.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

/** What is drawn on a wheel gets out of focus towards its sides, by as much as it turns away from the eye there. */
@Composable
internal fun Modifier.rounding(): Modifier {
    val along = remember { RuntimeShader(ROUNDING) }
    val across = remember { RuntimeShader(ROUNDING) }
    // A layer with an effect cuts off what is drawn outside of it, like the long numbers while the phone is on its side.
    return layout { measurable, constraints ->
        val room = ROOM.roundToPx()
        val wheel = measurable.measure(constraints.offset(vertical = 2 * room))
        layout(wheel.width, wheel.height - 2 * room) { wheel.place(0, -room) }
    }.graphicsLayer {
        for (shader in listOf(along, across)) shader.setFloatUniform("width", size.width)
        along.setFloatUniform("most", 9.dp.toPx(), 0f)
        across.setFloatUniform("most", 0f, 5.dp.toPx())
        renderEffect = RenderEffect.createChainEffect(
            RenderEffect.createRuntimeShaderEffect(across, "content"), RenderEffect.createRuntimeShaderEffect(along, "content"),
        ).asComposeRenderEffect()
    }.padding(vertical = ROOM)
}

private val ROOM = 16.dp

/** A blur in one direction that is [most] at both ends and nothing in the middle: as deep as a round wheel is there. */
private const val ROUNDING = """
    uniform shader content;
    uniform float width;
    uniform float2 most;

    half4 main(float2 p) {
        float side = clamp(abs(p.x / width * 2 - 1), 0, 1);
        float2 far = most * (1 - sqrt(1 - side * side));
        if (far.x + far.y < 0.25) return content.eval(p);
        half4 sum = half4(0);
        float all = 0;
        for (int i = -10; i <= 10; i++) {
            float at = float(i) / 10, weight = exp(-4 * at * at);
            sum += content.eval(p + far * at) * weight;
            all += weight;
        }
        return sum / all;
    }
"""
