package com.macle.royaleassist.overlay

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.annotation.RequiresApi

/** A rounded lens over [frame] (the game under the card): refraction, colour split, frost, rim light. */
@RequiresApi(33)
class GlassDrawable(private val density: Float) : Drawable() {
    private val shader = RuntimeShader(SKSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()

    var frame: Bitmap? = null
        set(value) {
            field = value
            invalidateSelf()
        }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val bmp = frame
        if (bmp == null || !canvas.isHardwareAccelerated) {
            paint.shader = null
            paint.color = 0xE6101216.toInt()
            canvas.drawRoundRect(0f, 0f, w, h, 28 * density, 28 * density, paint)
            return
        }
        val soft = Bitmap.createScaledBitmap(bmp, bmp.width / 4 + 1, bmp.height / 4 + 1, true)
        val source = BitmapShader(soft, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        matrix.setScale(w / soft.width, h / soft.height)
        source.filterMode = BitmapShader.FILTER_MODE_LINEAR
        source.setLocalMatrix(matrix)
        shader.setInputShader("img", source)
        shader.setFloatUniform("size", w, h)
        shader.setFloatUniform("radius", 28 * density)
        shader.setFloatUniform("dp", density)
        paint.color = -1
        paint.shader = shader
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        const val SKSL = """
            uniform shader img;
            uniform float2 size;
            uniform float radius;
            uniform float dp;

            // Optics ported from github.com/millkivey/liquid-glass (MIT, Copyright (c) 2026 millkivey).
            float sdf(float2 p) {
                float2 q = abs(p - size * 0.5) - size * 0.5 + radius;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
            }

            // "soft" edge profile: a quarter of a squircle melting into the flat top
            float height(float t) {
                float u = 1.0 - t;
                return pow(1.0 - u * u * u * u, 0.25);
            }

            // Snell's law: how far sideways the picture is seen d px from the rim
            float bendAt(float d) {
                float bezel = 30.0 * dp;
                if (d >= bezel) return 0.0;
                float depth = 40.0 * dp;
                float t = clamp(d / bezel, 0.02, 0.999);
                float slope = (height(t + 0.001) - height(t - 0.001)) / 0.002 * depth / bezel;
                float a = atan(slope);
                float b = asin(sin(a) / 1.5);
                return (height(t) * depth + 10.0 * dp) * tan(a - b);
            }

            half3 frost(float2 p) {
                float r = 2.5 * dp;
                half3 c = img.eval(p).rgb * 0.4;
                c += (img.eval(p + float2(r, 0)).rgb + img.eval(p - float2(r, 0)).rgb
                    + img.eval(p + float2(0, r)).rgb + img.eval(p - float2(0, r)).rgb) * 0.15;
                return c;
            }

            half4 main(float2 p) {
                float d = sdf(p);
                if (d > 0.5) return half4(0);
                float2 n = normalize(float2(
                    sdf(p + float2(1, 0)) - sdf(p - float2(1, 0)),
                    sdf(p + float2(0, 1)) - sdf(p - float2(0, 1))) + 0.0001);
                float inside = max(-d, 0.0);
                float2 q = p - n * bendAt(inside);
                // colours part a little along the rim
                float2 aside = float2(n.y, -n.x) * 0.8 * dp * (1.0 - smoothstep(0.0, 24.0 * dp, inside));
                half3 c = frost(q);
                c.r = frost(q - aside).r;
                c.b = frost(q + aside).b;
                float grey = dot(c, half3(0.299, 0.587, 0.114));
                c = mix(half3(grey), c, 1.5);
                c = mix(c, half3(0.04, 0.05, 0.08), 0.18);
                // a thin line where the edge faces the lamp, and a fainter one opposite
                float facing = dot(n, float2(-0.64, -0.77));
                float line = exp(-pow((inside / dp - 0.75) / 0.9, 2.0));
                float lit = pow(max(facing, 0.0), 3.0) + 0.6 * pow(max(-facing, 0.0), 3.0);
                c += line * (0.08 + 0.7 * lit);
                float alpha = clamp(0.5 - d, 0.0, 1.0);
                return half4(clamp(c, 0.0, 1.0) * alpha, alpha);
            }
        """
    }
}
