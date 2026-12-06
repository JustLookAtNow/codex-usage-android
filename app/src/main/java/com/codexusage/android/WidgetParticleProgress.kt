package com.codexusage.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object WidgetParticleProgress {
    // Reserve the same glow space at every quota, so reaching 100% never moves text.
    private data class Metrics(val height: Int, val top: Int, val bar: Int)

    private fun metrics(size: WidgetSize, singleWeekly: Boolean): Metrics {
        val bar = if (size == WidgetSize.LARGE && !singleWeekly) 9 else 5
        val inset = if (bar == 9) 5 else 4
        return if (size == WidgetSize.WIDE) Metrics(12, 3, bar)
        else Metrics(bar + inset * 2, inset, bar)
    }

    // Match the available width in the four horizontal-bar layouts. Keeping the
    // bitmap's physical aspect ratio preserves circular caps and isotropic blur.
    internal fun barWidthDp(widthDp: Float, size: WidgetSize, singleWeekly: Boolean): Float = when {
        size == WidgetSize.WIDE && singleWeekly -> (widthDp - 140f) / 2.4f
        size == WidgetSize.WIDE -> (widthDp - 148f) / 2f
        singleWeekly -> widthDp - 24f
        else -> (widthDp - 53f) / 2f
    }.coerceAtLeast(1f)

    private fun bitmap(widthDp: Float, size: WidgetSize, singleWeekly: Boolean): Bitmap {
        val width = (barWidthDp(widthDp, size, singleWeekly) * 48f / metrics(size, singleWeekly).height).roundToInt()
        return Bitmap.createBitmap(width.coerceAtLeast(1), 48, Bitmap.Config.ARGB_8888)
    }

    fun trackBounds(height: Int, style: WidgetStyle, size: WidgetSize, singleWeekly: Boolean,
        width: Int = 1000, full: Boolean = false): RectF {
        val metrics = metrics(size, singleWeekly)
        val track = RectF(0f, metrics.top * height.toFloat() / metrics.height, width.toFloat(),
            (metrics.top + metrics.bar) * height.toFloat() / metrics.height)
        // Reserve horizontal bleed only for the full bar. Without this inset
        // the bitmap crops the bloom right at each gold cap.
        if (full) track.inset(minOf(track.height() * 0.76f, width * 0.10f), 0f)
        return track
    }

    private fun fillPath(track: RectF, value: Double?): Path {
        val end = (track.width() * (value ?: 0.0).coerceIn(0.0, 100.0) / 100.0).toFloat()
        val radius = track.height() / 2f
        return Path().apply {
            if (end > 0f) addRoundRect(RectF(track.left, track.top, track.left + end, track.bottom),
                minOf(radius, end / 2f), radius, Path.Direction.CW)
        }
    }

    fun fillColor(context: Context, value: Double, quotaColor: Int): Int = when {
        value == 100.0 -> context.getColor(R.color.widget_progress_gold)
        value > 40.0 -> context.getColor(R.color.widget_progress_green)
        else -> ColorUtils.blendARGB(quotaColor, Color.WHITE, 0.36f)
    }

    fun particleColor(context: Context, value: Double): Int = when {
        value == 100.0 -> context.getColor(R.color.widget_particle_gold)
        value <= 15.0 -> context.getColor(R.color.widget_particle_ruby)
        value <= 40.0 -> context.getColor(R.color.widget_particle_amber)
        else -> Color.WHITE
    }

    fun tintParticles(context: Context, particles: RemoteViews, viewId: Int, value: Double) {
        particles.setColorStateList(viewId, "setIndeterminateTintList",
            ColorStateList.valueOf(particleColor(context, value)))
    }

    fun render(context: Context, value: Double?, color: Int, style: WidgetStyle, size: WidgetSize,
        singleWeekly: Boolean, widthDp: Float = 360f): Bitmap {
        val bitmap = bitmap(widthDp, size, singleWeekly)
        val track = trackBounds(bitmap.height, style, size, singleWeekly, bitmap.width, full = value == 100.0)
        if (value == 100.0) drawGoldAura(context, bitmap, track)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = context.getColor(if (style == WidgetStyle.GLASS) R.color.widget_glass_track else R.color.widget_track)
        }
        val filled = fillPath(track, value)
        if (value != null && value > 0.0 && value != 100.0) drawHalo(context, canvas, track, filled, value, color)
        canvas.drawRoundRect(track, track.height() / 2f, track.height() / 2f, paint)
        if (value == null || value <= 0.0) return bitmap
        val end = (track.width() * value.coerceAtMost(100.0) / 100.0).toFloat()
        canvas.save()
        canvas.clipPath(filled)
        val fill = fillColor(context, value, color)
        // Cross-sectional light gives the bar a luminous surface rather than
        // unrelated horizontal yellow patches. The ends share the same material.
        val colors = when {
            value == 100.0 -> intArrayOf(context.getColor(R.color.widget_gold_silk),
                ColorUtils.blendARGB(fill, context.getColor(R.color.widget_gold_silk), 0.45f), fill,
                ColorUtils.blendARGB(fill, context.getColor(R.color.widget_gold_silk), 0.22f), context.getColor(R.color.widget_gold_shadow))
            value > 40.0 -> intArrayOf(context.getColor(R.color.widget_progress_green_top),
                ColorUtils.blendARGB(fill, Color.WHITE, 0.12f), fill, fill,
                context.getColor(R.color.widget_progress_green_bottom))
            else -> intArrayOf(ColorUtils.blendARGB(fill, Color.WHITE, 0.20f), fill, fill, fill,
                ColorUtils.blendARGB(fill, Color.BLACK, 0.05f))
        }
        paint.shader = LinearGradient(0f, track.top, 0f, track.bottom, colors,
            floatArrayOf(0f, 0.22f, 0.50f, 0.76f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(track, paint)
        paint.shader = null
        // One static accent complements two drifting large flecks in wide bars;
        // the remaining smaller specks vary in position, size, and opacity.
        val wideParticles = size == WidgetSize.WIDE
        for (index in 0 until if (value == 100.0) 0 else 20) {
            val scatter = (index * 73 + 19) % 101
            val scaleX = bitmap.width / 1000f
            val x = (28f + index * 49f + if (wideParticles) (scatter % 23 - 11).toFloat() else 0f) * scaleX
            if (x >= end - 12f * scaleX) break
            val y = track.top + track.height() * (0.25f + (index * 37 % 53) / 100f)
            val large = wideParticles && index == 4
            val radiusX = (if (large) 7.5f else if (wideParticles) 3.5f + scatter % 3 else 3.5f) * scaleX
            val radiusY = track.height() * (if (wideParticles) {
                if (large) 0.15f else 0.065f + (scatter % 4) * 0.008f
            } else if (index % 4 == 0) 0.09f else 0.065f)
            val alpha = if (wideParticles) {
                if (large) 200 else 100 + scatter % 65
            } else if (index % 3 == 0) 150 else 80
            paint.color = ColorUtils.setAlphaComponent(particleColor(context, value), alpha)
            canvas.drawOval(x - radiusX, y - radiusY, x + radiusX, y + radiusY, paint)
        }
        if (value == 100.0) drawGoldRim(context, canvas, track, filled)
        canvas.restore()
        return bitmap
    }

    private fun drawGoldAura(context: Context, bitmap: Bitmap, track: RectF) {
        // Sample the distance to the actual rounded capsule. The outer tail
        // fills the reserved space, then reaches zero before adjacent text.
        val tint = context.getColor(R.color.widget_gold_aura) and 0x00ffffff
        val pixels = IntArray(bitmap.width * bitmap.height)
        val radius = minOf(track.width(), track.height()) / 2f
        val axisStart = track.left + radius
        val axisEnd = track.right - radius
        for (y in 0 until bitmap.height) {
            val dy = abs(y + 0.5f - track.centerY())
            val yReach = if (y < track.centerY()) track.top else bitmap.height - track.bottom
            for (x in 0 until bitmap.width) {
                val px = x + 0.5f
                val dx = abs(px - px.coerceIn(axisStart, maxOf(axisStart, axisEnd)))
                val distance = if (dx == 0f) dy else sqrt(dx * dx + dy * dy)
                val xWeight = if (distance > 0f) dx / distance else 0f
                val reach = (yReach + (track.left - yReach) * xWeight - 0.5f).coerceAtLeast(0.5f)
                val t = ((distance - radius) / reach).coerceIn(0f, 1f)
                val falloff = 1f - t * t
                val alpha = (190f * falloff * falloff).roundToInt()
                if (alpha > 0) pixels[y * bitmap.width + x] = (alpha shl 24) or tint
            }
        }
        bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private fun drawHalo(context: Context, canvas: Canvas, track: RectF, filled: Path, value: Double, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = ColorUtils.setAlphaComponent(fillColor(context, value, color), 52)
            maskFilter = BlurMaskFilter(track.height() * 0.24f, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawPath(filled, paint)
    }

    private fun drawGoldRim(context: Context, canvas: Canvas, track: RectF, filled: Path) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = track.height() * 0.16f
            shader = LinearGradient(0f, track.top, 0f, track.bottom,
                intArrayOf(ColorUtils.blendARGB(context.getColor(R.color.widget_gold_silk), Color.WHITE, 0.55f),
                    ColorUtils.setAlphaComponent(context.getColor(R.color.widget_gold_silk), 35),
                    ColorUtils.setAlphaComponent(context.getColor(R.color.widget_gold_silk), 180)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        }
        canvas.drawPath(filled, paint)
    }

    private fun mask(context: Context, value: Double?, style: WidgetStyle, size: WidgetSize,
        singleWeekly: Boolean, widthDp: Float): Bitmap {
        val bitmap = bitmap(widthDp, size, singleWeekly)
        val track = trackBounds(bitmap.height, style, size, singleWeekly, bitmap.width)
        val path = Path().apply { addRoundRect(track, track.height() / 2f, track.height() / 2f, Path.Direction.CW) }
        path.op(fillPath(track, value), Path.Op.DIFFERENCE)
        Canvas(bitmap).drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = context.getColor(if (style == WidgetStyle.GLASS) R.color.widget_glass_track else R.color.widget_track)
        })
        return bitmap
    }

    fun apply(context: Context, views: RemoteViews, index: Int, value: Double?, style: WidgetStyle,
        size: WidgetSize, singleWeekly: Boolean, visible: Boolean, widthDp: Float = 360f) {
        val container = if (index == 0) R.id.widget_primary_progress_container else R.id.widget_weekly_progress_container
        val particles = if (index == 0) R.id.widget_primary_particles else R.id.widget_weekly_particles
        val maskId = if (index == 0) R.id.widget_primary_particle_mask else R.id.widget_weekly_particle_mask
        val metrics = metrics(size, singleWeekly)
        views.setViewVisibility(container, if (visible) View.VISIBLE else View.GONE)
        views.setViewLayoutHeight(container, metrics.height.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
        views.setViewLayoutMargin(container, RemoteViews.MARGIN_TOP, 0f, TypedValue.COMPLEX_UNIT_DIP)
        views.setViewLayoutMargin(container, RemoteViews.MARGIN_BOTTOM, 0f, TypedValue.COMPLEX_UNIT_DIP)
        // Clear children on reapply so quota changes stop the previous effect
        // and refreshes never accumulate animators.
        views.removeAllViews(particles)
        val animated = visible && value != null && value > 0.0
        val full = value == 100.0
        views.setViewVisibility(maskId, if (animated && !full) View.VISIBLE else View.GONE)
        if (animated) {
            views.setViewLayoutHeight(particles, (if (full) metrics.height else metrics.bar).toFloat(), TypedValue.COMPLEX_UNIT_DIP)
            views.setViewLayoutMargin(particles, RemoteViews.MARGIN_TOP, (if (full) 0 else metrics.top).toFloat(), TypedValue.COMPLEX_UNIT_DIP)
            val animation = RemoteViews(context.packageName,
                when {
                    full -> R.layout.widget_gold_progress_particles
                    size == WidgetSize.WIDE -> R.layout.widget_wide_progress_particles
                    else -> R.layout.widget_progress_particles
                })
            if (!full) tintParticles(context, animation, R.id.widget_progress_particles, value!!)
            views.addView(particles, animation)
            // This bitmap masks the unfilled track. It scales with the bar, so
            // particles stay inside the true quota at every launcher width.
            if (!full) views.setImageViewBitmap(maskId, mask(context, value, style, size, singleWeekly, widthDp))
            else views.setImageViewResource(maskId, 0)
        } else {
            views.setImageViewResource(maskId, 0)
        }
    }
}
