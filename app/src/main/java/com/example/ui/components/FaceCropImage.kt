package com.example.ui.components

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import coil.transform.Transformation
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coil [Transformation] that crops a photo around a normalized face bounding box `[x1, y1, x2, y2]`
 * with generous framing margin so face clusters show crisp, centered portraits even in wide group shots.
 */
private class NormalizedFaceCropTransformation(
    private val x1: Float,
    private val y1: Float,
    private val x2: Float,
    private val y2: Float
) : Transformation {

    override val cacheKey: String =
        "face_crop_${(x1 * 1000).roundToInt()}_${(y1 * 1000).roundToInt()}_${(x2 * 1000).roundToInt()}_${(y2 * 1000).roundToInt()}"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val w = input.width
        val h = input.height
        if (w <= 4 || h <= 4) return input

        val bw = (x2 - x1).coerceAtLeast(0.05f)
        val bh = (y2 - y1).coerceAtLeast(0.05f)
        // Expand crop by 35% margin on each side for natural head/shoulders framing
        val padX = bw * 0.35f
        val padY = bh * 0.35f

        val left = ((x1 - padX).coerceIn(0f, 0.95f) * w).roundToInt()
        val top = ((y1 - padY).coerceIn(0f, 0.95f) * h).roundToInt()
        val right = ((x2 + padX).coerceIn(0.05f, 1f) * w).roundToInt()
        val bottom = ((y2 + padY).coerceIn(0.05f, 1f) * h).roundToInt()

        val cropW = max(1, min(w - left, right - left))
        val cropH = max(1, min(h - top, bottom - top))
        if (cropW < 8 || cropH < 8) return input

        return runCatching {
            Bitmap.createBitmap(input, left, top, cropW, cropH)
        }.getOrDefault(input)
    }
}

/**
 * Displays a face crop centered on [bboxNorm] (`[x1, y1, x2, y2]` normalized 0..1) from [mobileUri],
 * or a Material 3 placeholder icon when no URI is available.
 */
@Composable
fun FaceCropImage(
    mobileUri: String?,
    bboxNorm: FloatArray?,
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cropTransform = remember(bboxNorm?.getOrNull(0), bboxNorm?.getOrNull(1), bboxNorm?.getOrNull(2), bboxNorm?.getOrNull(3)) {
        if (bboxNorm != null && bboxNorm.size == 4 && bboxNorm[2] > bboxNorm[0] && bboxNorm[3] > bboxNorm[1]) {
            NormalizedFaceCropTransformation(bboxNorm[0], bboxNorm[1], bboxNorm[2], bboxNorm[3])
        } else {
            null
        }
    }

    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        val parsedUri = remember(mobileUri) {
            mobileUri?.takeIf { it.isNotBlank() }?.let { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
        }
        if (parsedUri != null) {
            val request = remember(parsedUri, cropTransform) {
                ImageRequest.Builder(context)
                    .data(parsedUri)
                    .crossfade(true)
                    .size(if (cropTransform != null) 1024 else 320)
                    .apply {
                        if (cropTransform != null) {
                            transformations(cropTransform)
                        }
                    }
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Default.Face,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp)
            )
        }
    }
}
