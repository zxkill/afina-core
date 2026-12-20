package dev.afina.core.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import dev.afina.core.integrations.VisualSpeechState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.sin

data class SceneShape(
    val type: String,
    val x: Float, val y: Float, val w: Float, val h: Float,
    val radius: Float = 0f,
    val x2: Float = 0f, val y2: Float = 0f,
    val color: Long = 0xFF4FBF8C,
    val alpha: Float = 1f,
    val stroke: Float = 0f,
    val points: List<Pair<Float, Float>> = emptyList(),
)

data class SceneLayer(val role: String, val shapes: List<SceneShape>)

data class PresenceScene(
    val title: String,
    val width: Float,
    val height: Float,
    val background: Long,
    val layers: List<SceneLayer>,
)

object PresenceSceneParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String?): PresenceScene? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val layers = root["layers"]?.jsonArray?.map { layerEl ->
                val layer = layerEl.jsonObject
                val shapes = layer["shapes"]?.jsonArray?.map { shapeEl ->
                    val s = shapeEl.jsonObject
                    val points = s["points"]?.jsonArray?.mapNotNull { p ->
                        val arr = p as? JsonArray ?: return@mapNotNull null
                        val px = arr.getOrNull(0)?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return@mapNotNull null
                        val py = arr.getOrNull(1)?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return@mapNotNull null
                        px to py
                    }.orEmpty()
                    SceneShape(
                        type = s["type"]?.jsonPrimitive?.contentOrNull ?: "rect",
                        x = s["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        y = s["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        w = s["w"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        h = s["h"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        radius = s["radius"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        x2 = s["x2"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        y2 = s["y2"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        color = parseColor(s["color"]?.jsonPrimitive?.contentOrNull),
                        alpha = (s["alpha"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 1f).coerceIn(0f, 1f),
                        stroke = s["stroke"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f,
                        points = points,
                    )
                }.orEmpty()
                SceneLayer(layer["role"]?.jsonPrimitive?.contentOrNull ?: "static", shapes)
            }.orEmpty()
            PresenceScene(
                title = root["title"]?.jsonPrimitive?.contentOrNull ?: "",
                width = (root["width"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 640f).coerceAtLeast(1f),
                height = (root["height"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 480f).coerceAtLeast(1f),
                background = parseColor(root["background"]?.jsonPrimitive?.contentOrNull ?: "#0E1116"),
                layers = layers,
            )
        }.getOrNull()
    }

    private fun parseColor(raw: String?): Long {
        val s = raw?.trim()?.removePrefix("#") ?: return 0xFF4FBF8C
        val hex = when (s.length) {
            6 -> "FF$s"
            8 -> s
            else -> return 0xFF4FBF8C
        }
        return hex.toLongOrNull(16) ?: 0xFF4FBF8C
    }
}

object PresenceRenderer {
    /** Idle animation is frozen in static/reduced modes; mouth follows speech only while speaking. */
    fun layerTransform(
        role: String, speech: VisualSpeechState, timeMs: Long, staticMode: Boolean,
    ): Pair<Float, Float> { // scaleY, translateY in scene units
        val frozen = staticMode
        return when (role) {
            "breath" -> {
                val sy = if (frozen) 1f else 1f + 0.012f * sin(timeMs / 950.0).toFloat()
                sy to 0f
            }
            "hand" -> {
                val dy = if (frozen) 0f else 3.5f * sin(timeMs / 760.0).toFloat()
                if (speech.gesture == "explain" && !frozen) 1.02f to dy - 3f else 1f to dy
            }
            "eyes" -> {
                val blink = !frozen && (timeMs % 4300L) in 0L..120L
                (if (blink) 0.14f else 1f) to 0f
            }
            "mouth" -> {
                val mouth = when {
                    frozen -> if (speech.speaking) 0.45f else 0.22f
                    speech.speaking -> speech.mouthOpen.coerceIn(0f, 1f).let { 0.18f + 0.82f * it }
                    else -> 0.22f
                }
                mouth to 0f
            }
            else -> 1f to 0f
        }
    }

    @Composable
    fun SceneCanvas(
        scene: PresenceScene,
        speech: VisualSpeechState,
        timeMs: Long,
        modifier: Modifier = Modifier,
        staticMode: Boolean = false,
    ) {
        Canvas(modifier) {
            drawPresenceScene(scene, speech, timeMs, staticMode)
        }
    }
}

fun DrawScope.drawPresenceScene(
    scene: PresenceScene, speech: VisualSpeechState, timeMs: Long, staticMode: Boolean,
) {
    val sx = size.width / scene.width
    val sy = size.height / scene.height
    drawRect(color = Color(scene.background), size = size)
    for (layer in scene.layers) {
        val (layerScaleY, layerDy) = PresenceRenderer.layerTransform(layer.role, speech, timeMs, staticMode)
        val minY = layer.shapes.minOfOrNull { minOf(it.y, it.y - it.h / 2f) } ?: 0f
        val maxY = layer.shapes.maxOfOrNull { maxOf(it.y, it.y + it.h / 2f) } ?: scene.height
        val cy = (minY + maxY) / 2f
        scale(scaleX = 1f, scaleY = layerScaleY, pivot = Offset(size.width / 2f, cy * sy)) {
            translate(0f, layerDy * sy) {
                for (shape in layer.shapes) drawShape(shape, sx, sy)
            }
        }
    }
}

private fun DrawScope.drawShape(s: SceneShape, sx: Float, sy: Float) {
    val color = Color(s.color).copy(alpha = s.alpha)
    val stroke = Stroke(width = (s.stroke * sx).coerceAtLeast(1f))
    when (s.type) {
        "rect" -> drawRect(color = color, topLeft = Offset(s.x * sx, s.y * sy), size = Size(s.w * sx, s.h * sy))
        "roundRect" -> drawRoundRect(
            color = color, topLeft = Offset(s.x * sx, s.y * sy), size = Size(s.w * sx, s.h * sy),
            cornerRadius = CornerRadius(s.radius * sx, s.radius * sy),
        )
        "circle" -> drawCircle(color = color, radius = s.radius * minOf(sx, sy), center = Offset(s.x * sx, s.y * sy))
        "ellipse" -> drawOval(
            color = color, topLeft = Offset((s.x - s.w / 2f) * sx, (s.y - s.h / 2f) * sy),
            size = Size(s.w * sx, s.h * sy),
        )
        "line" -> drawLine(color = color, start = Offset(s.x * sx, s.y * sy), end = Offset(s.x2 * sx, s.y2 * sy), strokeWidth = (s.stroke.coerceAtLeast(1f)) * sx)
        "polygon" -> {
            if (s.points.size >= 2) {
                val path = Path()
                s.points.forEachIndexed { index, (px, py) ->
                    if (index == 0) path.moveTo(px * sx, py * sy) else path.lineTo(px * sx, py * sy)
                }
                path.close()
                if (s.stroke > 0f) drawPath(path, color, style = stroke) else drawPath(path, color)
            }
        }
        "arc" -> {
            drawArc(
                color = color, startAngle = s.x2, sweepAngle = s.y2, useCenter = false,
                topLeft = Offset((s.x - s.w / 2f) * sx, (s.y - s.h / 2f) * sy),
                size = Size(s.w * sx, s.h * sy),
                style = Stroke(width = (s.stroke.coerceAtLeast(1f)) * sx),
            )
        }
    }
}

/** Deterministic bitmap renderer for device screenshots/artifacts and frame-cost comparison. */
object PresenceBitmapRenderer {
    fun render(
        scene: PresenceScene, speech: VisualSpeechState, timeMs: Long, staticMode: Boolean,
        width: Int = 800, height: Int = 600,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        renderOn(canvas, width.toFloat(), height.toFloat(), scene, speech, timeMs, staticMode)
        return bmp
    }

    fun renderOn(
        canvas: Canvas, width: Float, height: Float, scene: PresenceScene,
        speech: VisualSpeechState, timeMs: Long, staticMode: Boolean,
    ) {
        canvas.drawColor(AndroidColor.rgb(8, 10, 14))
        val sx = width / scene.width
        val sy = height / scene.height
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val bg = Paint().apply { color = scene.background.toInt() }
        canvas.drawRect(0f, 0f, width, height, bg)
        for (layer in scene.layers) {
            val (layerScaleY, layerDy) = PresenceRenderer.layerTransform(layer.role, speech, timeMs, staticMode)
            val minY = layer.shapes.minOfOrNull { minOf(it.y, it.y - it.h / 2f) } ?: 0f
            val maxY = layer.shapes.maxOfOrNull { maxOf(it.y, it.y + it.h / 2f) } ?: scene.height
            val cy = (minY + maxY) / 2f * sy
            canvas.save()
            canvas.scale(1f, layerScaleY, width / 2f, cy)
            canvas.translate(0f, layerDy * sy)
            for (s in layer.shapes) drawAndroidShape(canvas, s, sx, sy, fill, stroke)
            canvas.restore()
        }
    }

    private fun drawAndroidShape(
        canvas: Canvas, s: SceneShape, sx: Float, sy: Float, fill: Paint, stroke: Paint,
    ) {
        val color = s.color.toInt().let { argb ->
            AndroidColor.argb((s.alpha * 255).toInt(), AndroidColor.red(argb), AndroidColor.green(argb), AndroidColor.blue(argb))
        }
        fill.color = color
        stroke.color = color
        stroke.strokeWidth = (s.stroke.coerceAtLeast(1f)) * sx
        when (s.type) {
            "rect" -> canvas.drawRect(s.x * sx, s.y * sy, (s.x + s.w) * sx, (s.y + s.h) * sy, fill)
            "roundRect" -> canvas.drawRoundRect(RectF(s.x * sx, s.y * sy, (s.x + s.w) * sx, (s.y + s.h) * sy), s.radius * sx, s.radius * sy, fill)
            "circle" -> canvas.drawCircle(s.x * sx, s.y * sy, s.radius * minOf(sx, sy), fill)
            "ellipse" -> canvas.drawOval(RectF((s.x - s.w / 2f) * sx, (s.y - s.h / 2f) * sy, (s.x + s.w / 2f) * sx, (s.y + s.h / 2f) * sy), fill)
            "line" -> canvas.drawLine(s.x * sx, s.y * sy, s.x2 * sx, s.y2 * sy, stroke)
            "polygon" -> {
                if (s.points.size >= 2) {
                    val path = AndroidPath()
                    s.points.forEachIndexed { idx, (px, py) ->
                        if (idx == 0) path.moveTo(px * sx, py * sy) else path.lineTo(px * sx, py * sy)
                    }
                    path.close()
                    canvas.drawPath(path, if (s.stroke > 0f) stroke else fill)
                }
            }
            "arc" -> {
                val oval = RectF((s.x - s.w / 2f) * sx, (s.y - s.h / 2f) * sy, (s.x + s.w / 2f) * sx, (s.y + s.h / 2f) * sy)
                canvas.drawArc(oval, s.x2, s.y2, false, stroke)
            }
        }
    }
}
