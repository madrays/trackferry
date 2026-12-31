package com.trackferry.nativeapp.design

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.toArgb

/**
 * Android 13+（API 33+）原生 AGSL 液态柔光玻璃光学折射引擎：
 * 严格还原 `web/src/stage/bend.ts` 与参考图「柔光玻璃」光学质感：
 * 1. 基于圆角矩形 SDF 的真实球面凸透镜折射位移 `bend = 1 - sqrt(1 - e^2)`；
 * 2. 边缘微弱 RGB 棱镜色散（R×1.07 / G×1.00 / B×0.93）；
 * 3. 水晶高透色彩饱和度增强（1.48×），杜绝灰闷塑料感；
 * 4. 柔和费涅尔曲面内反射光带（贴合弧面自然过渡，告别生硬死白描边）。
 */
internal object LiquidGlassRefraction {

    private const val AGSL_LIQUID_LENS = """
        uniform shader content;
        uniform float2 resolution;
        uniform float cornerRadius;
        uniform float rimWidth;
        uniform float maxDisp;
        uniform float isDark;
        uniform float tintAlpha;
        layout(color) uniform half4 surfaceColor;

        float sdRoundBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
        }

        half4 main(float2 fragCoord) {
            float2 halfSize = max(resolution * 0.5, float2(1.0));
            float r = min(cornerRadius, min(halfSize.x, halfSize.y));
            float2 p = fragCoord - halfSize;

            // 圆角矩形有向距离与外法线（精确对齐 bend.ts lensMap）
            float2 q = abs(p) - halfSize + float2(r);
            float2 m = max(q, 0.0);
            float l = length(m);
            float d = l + min(max(q.x, q.y), 0.0) - r;

            float2 n = float2(0.0);
            if (l > 0.001) {
                n = m / l;
            } else if (q.x > q.y) {
                n = float2(1.0, 0.0);
            } else {
                n = float2(0.0, 1.0);
            }
            n.x *= (p.x < 0.0) ? -1.0 : 1.0;
            n.y *= (p.y < 0.0) ? -1.0 : 1.0;

            float b = max(rimWidth, 1.0);
            float e = 1.0 - clamp(-d / b, 0.0, 1.0);
            // 球面凸透镜精确弯折曲线
            float bend = 1.0 - sqrt(max(0.0, 1.0 - e * e));
            float2 disp = -n * bend * maxDisp;

            // 边缘微弱 RGB 色散采样，并安全钳制在纹理边界内防黑边
            float2 uvR = clamp(fragCoord + disp * 1.07, float2(0.5), resolution - float2(0.5));
            float2 uvG = clamp(fragCoord + disp, float2(0.5), resolution - float2(0.5));
            float2 uvB = clamp(fragCoord + disp * 0.93, float2(0.5), resolution - float2(0.5));

            half4 sR = content.eval(uvR);
            half4 sG = content.eval(uvG);
            half4 sB = content.eval(uvB);
            float3 rgb = float3(sR.r, sG.g, sB.b)
                + surfaceColor.rgb * (1.0 - float3(sR.a, sG.a, sB.a));

            // 1.48x 晶体色彩饱和度增强，透出鲜活通透色彩
            float lum = dot(rgb, float3(0.2126, 0.7152, 0.0722));
            rgb = clamp(mix(float3(lum), rgb, 1.48), 0.0, 1.0);

            // 极轻液态玻璃底韵 + 顶部柔和曲面高光（绝不发闷）
            float yNorm = clamp(fragCoord.y / max(resolution.y, 1.0), 0.0, 1.0);
            float topGlow = pow(max(0.0, 1.0 - yNorm * 2.2), 2.0);

            // 迷你条滑过逆光封面时收住亮度范围，与旁边的底栏一致。
            float glare = isDark > 0.5 ? lum : 1.0 - lum;
            float transmission = (1.0 - tintAlpha) / (1.0 + 2.9 * max(0.0, glare - 0.17));
            rgb = mix(float3(surfaceColor.rgb), rgb, transmission);
            rgb = mix(rgb, float3(1.0), topGlow * ((isDark > 0.5) ? 0.06 : 0.05));

            // 费涅尔柔和内折射高光（左上/右下对角自然渐变，无锯齿无死白边）
            float edgeGlow = pow(e, (isDark > 0.5) ? 3.2 : 6.0);
            float diag = clamp(dot(normalize(n + float2(0.0001)), normalize(float2(-0.68, -0.73))), -1.0, 1.0);
            float spec = 0.28 + 0.72 * max(diag, -diag * 0.65);
            // 浅底已经接近白色，只按剩余亮度提亮，避免封面旁出现一圈饱和白带。
            float3 rim = (isDark > 0.5) ? float3(0.28) : (float3(1.0) - rgb) * 0.36;
            rgb = clamp(rgb + rim * (edgeGlow * spec), 0.0, 1.0);

            return half4(half3(rgb), 1.0);
        }
    """

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun createShader(): Any? = runCatching { RuntimeShader(AGSL_LIQUID_LENS) }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun createEffect(
        holder: Any?,
        widthPx: Float,
        heightPx: Float,
        cornerRadiusPx: Float,
        isDark: Boolean,
        tintAlpha: Float,
        surfaceColor: Color,
    ): androidx.compose.ui.graphics.RenderEffect? {
        if (widthPx < 4f || heightPx < 4f) return null
        return runCatching {
            val shader = holder as? RuntimeShader ?: return null
            val rimWidth = minOf(widthPx * 0.5f, heightPx * 0.5f, 72f)
            val maxDisp = rimWidth * 0.58f
            shader.setFloatUniform("resolution", widthPx, heightPx)
            shader.setFloatUniform("cornerRadius", cornerRadiusPx.coerceAtLeast(1f))
            shader.setFloatUniform("rimWidth", rimWidth)
            shader.setFloatUniform("maxDisp", maxDisp)
            shader.setFloatUniform("isDark", if (isDark) 1f else 0f)
            shader.setFloatUniform("tintAlpha", tintAlpha.coerceIn(0f, 0.85f))
            shader.setColorUniform("surfaceColor", surfaceColor.toArgb())
            RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
        }.getOrNull()
    }
}

/**
 * 底栏在同一个 Haze 纹理上合并外壳弯折、局部放大和折射。仅运动透镜的窄边分色采样。
 * 透镜面不在纹理里，切页、收起或退回普通毛玻璃时也不会把文字卷进来。
 */
private const val DOCK_AGSL = """
    uniform shader content;
    uniform float2 resolution;
    uniform float cornerRadius;
    uniform float isDark;
    uniform float tintAlpha;
    layout(color) uniform half4 surfaceColor;
    uniform float4 lensBox;     // 中心、未缩放的半宽高
    uniform float4 lensShape;   // 横纵缩放、圆角、可见度
    uniform float4 optics;      // 抬升、有向伸展、放大、色散

    // xy 为外法线，z 为到圆角矩形的有符号距离。
    float3 edgeOf(float2 p, float2 extent, float radius) {
        float2 q = abs(p) - extent + float2(radius);
        float2 m = max(q, 0.0);
        float len = length(m);
        float2 n = len > 0.001 ? m / len :
            (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        return float3(n * sign(p), len + min(max(q.x, q.y), 0.0) - radius);
    }

    float3 behind(float2 point) {
        float2 uv = clamp(point, float2(0.5), resolution - float2(0.5));
        half4 texel = content.eval(uv);
        return float3(texel.rgb) + float3(surfaceColor.rgb) * (1.0 - texel.a);
    }

    half4 main(float2 coord) {
        float2 extent = resolution * 0.5;
        float radius = min(cornerRadius, min(extent.x, extent.y));
        float3 shell = edgeOf(coord - extent, extent, radius);
        float edge = 1.0 - smoothstep(0.0, radius * 0.62, -shell.z);
        float curve = 1.0 - sqrt(max(0.0, 1.0 - edge * edge));
        float2 uv = coord - shell.xy * (curve * radius * 0.34);

        float2 local = coord - lensBox.xy;
        float2 split = float2(0.0);
        float shine = 0.0;
        float shade = 0.0;
        float2 reach = lensBox.zw * lensShape.xy * 1.24;
        if (lensShape.w > 0.0 && abs(local.x) < reach.x && abs(local.y) < reach.y) {
            float r = max(1.0, lensShape.z);
            float3 lens = edgeOf(local / lensShape.xy, lensBox.zw, r);
            float d = lens.z / r;
            float wet = lensShape.w;
            float lifted = optics.x;
            float core = 1.0 - smoothstep(-0.39, -0.04, d);
            float band = smoothstep(-0.40, -0.07, d) * (1.0 - smoothstep(-0.07, 0.0, d));
            // 核心向中心收拢，靠边时沿曲面法线偏折，越过轮廓后回到外壳自己的采样点。
            uv -= wet * (local * core * optics.z + lens.xy * band * r * (0.065 + 0.14 * lifted));
            split = lens.xy * (r * band * optics.w * wet);

            float facing = dot(lens.xy, float2(-0.49 + 0.28 * optics.y, -0.78));
            float rim = 1.0 - smoothstep(0.0, 0.12, abs(d + 0.046));
            shine = wet * rim * max(facing, -0.48 * facing) * (0.10 + 0.27 * lifted);
            float contact = smoothstep(-0.04, 0.02, d) * (1.0 - smoothstep(0.02, 0.22, d));
            shade = wet * contact * (0.48 + 0.4 * lens.y) * (0.08 + 0.15 * lifted);
            shade *= smoothstep(0.0, radius * 0.11, -shell.z);
        }

        float3 rgb = behind(uv);
        if (dot(split, split) > 0.0025) {
            rgb.r = behind(uv - split).r;
            rgb.b = behind(uv + split).b;
        }
        // 对逆光背景压低反差，保留水面和封面本来的明暗顺序。
        float lum = dot(rgb, float3(0.2126, 0.7152, 0.0722));
        float glare = isDark > 0.5 ? lum : 1.0 - lum;
        float transmission = (1.0 - tintAlpha) / (1.0 + 2.9 * max(0.0, glare - 0.17));
        rgb = clamp(mix(float3(lum), rgb, 1.24), 0.0, 1.0);
        rgb = mix(float3(surfaceColor.rgb), rgb, transmission);
        float key = dot(shell.xy, float2(-0.59, -0.80));
        float highlight = max(key, -0.54 * key) * edge * edge;
        float top = 1.0 - smoothstep(0.0, 0.46, coord.y / resolution.y);
        float light = (highlight * 0.52 + top * 0.09 + shine) * (isDark > 0.5 ? 0.54 : 1.0);
        rgb *= 1.0 - shade - 0.06 * edge * max(0.0, shell.y);
        return half4(half3(mix(rgb, float3(1.0), light)), 1.0);
    }
"""

/** RenderEffect 创建时会复制 uniform，只有局部坐标或形变改变时才需要新效果。 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class DockRefraction(
    cornerRadius: Float,
    dark: Boolean,
    tint: Float,
    surface: Color,
) {
    private val shader = RuntimeShader(DOCK_AGSL).apply {
        setFloatUniform("cornerRadius", cornerRadius)
        setFloatUniform("isDark", if (dark) 1f else 0f)
        setFloatUniform("tintAlpha", tint.coerceIn(0f, 1f))
        setColorUniform("surfaceColor", surface.toArgb())
    }
    private var lastSize = Size.Zero
    private var lastLens: DockLensFrame? = null
    private var lastEffect: androidx.compose.ui.graphics.RenderEffect? = null
    var failed by mutableStateOf(false)
        private set

    fun effect(size: Size, lens: DockLensFrame?): androidx.compose.ui.graphics.RenderEffect? {
        if (failed || size.minDimension < 1f) return null
        if (size == lastSize && lastLens == lens) return lastEffect
        return try {
            if (size != lastSize) shader.setFloatUniform("resolution", size.width, size.height)
            if (lens == null) {
                shader.setFloatUniform("lensBox", 0f, 0f, 0f, 0f)
                shader.setFloatUniform("lensShape", 1f, 1f, 1f, 0f)
                shader.setFloatUniform("optics", 0f, 0f, 0f, 0f)
            } else {
                shader.setFloatUniform("lensBox", lens.centerX, lens.centerY, lens.halfWidth, lens.halfHeight)
                shader.setFloatUniform("lensShape", lens.scaleX, lens.scaleY, lens.radius, lens.opacity)
                shader.setFloatUniform("optics", lens.lift, lens.stretch, lens.zoom, lens.dispersion)
            }
            lastEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
            lastSize = size
            lastLens = lens
            lastEffect
        } catch (_: RuntimeException) {
            // 不在每次触摸时反复尝试不支持的图形路径。
            failed = true
            null
        }
    }
}
