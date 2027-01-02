package me.diksu.ultra.ui.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import java.io.File

/**
 * The home picture's own colour, for the polished (Miuix) build's Monet palette.
 *
 * With a picture behind the pages, a palette seeded from the *system* wallpaper is a colour the
 * reader never sees in this app: the accent, the containers and the tinted text all belong to some
 * other image. Seeding from the picture the app actually draws puts the two in step — the accent is
 * the picture's dominant hue, so cards, switches and the status card's tint read as part of it.
 *
 * With no picture of the reader's own there is nothing to match, and the caller falls back to the
 * system Monet colour.
 */
object WallpaperPalette {

    /**
     * A representative colour of [file], or null when there is no usable picture.
     *
     * The picture is decoded small (the palette only needs the overall impression, not detail) and
     * scored with a simplified significance pass: pixels are bucketed by hue, and the bucket that
     * carries the most *colour* wins. Plain weight would hand every photograph back a near-grey,
     * because most photographs are mostly grey.
     */
    fun seedColor(file: File): Color? {
        val bitmap = decodeSmall(file) ?: return null
        return try {
            dominant(bitmap)?.let { Color(it) }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /** [file] scaled down to a thumbnail: enough to take the overall colour from. */
    private fun decodeSmall(file: File): Bitmap? = runCatching {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // 96px on the long edge is plenty: more pixels only cost time on every picture change.
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > SAMPLE_EDGE) sample *= 2
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                // The palette is a few numbers, not a picture: a low-cost decode is enough.
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }.getOrNull()

    /**
     * The colour standing for [bitmap]: the most significant hue bucket, returned at a chroma and
     * tone the palette builder can work with. Null when the picture carries no colour at all
     * (a greyscale image), which is the caller's cue to keep the system seed.
     */
    private fun dominant(bitmap: Bitmap): Int? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null

        // 36 buckets of 10 degrees: fine enough to separate two distinct hues in one picture,
        // coarse enough that a gradient does not split its own hue across buckets.
        val buckets = IntArray(HUE_BUCKETS) { -1 }
        val weights = FloatArray(HUE_BUCKETS)

        val stepX = maxOf(1, width / SCAN_EDGE)
        val stepY = maxOf(1, height / SCAN_EDGE)
        var x = 0
        while (x < width) {
            var y = 0
            while (y < height) {
                val argb = bitmap.getPixel(x, y)
                if (argb ushr 24 >= MIN_ALPHA) {
                    score(argb, buckets, weights)
                }
                y += stepY
            }
            x += stepX
        }

        var best = -1
        var bestWeight = 0f
        for (i in buckets.indices) {
            if (weights[i] > bestWeight) {
                bestWeight = weights[i]
                best = i
            }
        }
        if (best < 0) return null

        // The bucket holds a mean colour already close to the picture's own; keep it, but lift a
        // very dark or very washed-out picture into a range a palette can actually be built from.
        val candidate = buckets[best]
        return normalize(candidate)
    }

    /** Adds one pixel to the bucket its hue falls in, weighting it by how much colour it carries. */
    private fun score(argb: Int, buckets: IntArray, weights: FloatArray) {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(argb, hsv)
        val saturation = hsv[1]
        val value = hsv[2]
        // Colourless pixels decide nothing; near-black ones only drag the mean down.
        if (saturation < MIN_SATURATION || value < MIN_VALUE) return
        val index = ((hsv[0] / 360f) * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)
        // Chroma, not count: a small saturated area says more about the picture's colour than a
        // large washed-out one. Value enters so a mid-tone counts for more than a near-white.
        val weight = saturation * value
        weights[index] += weight
        val previous = buckets[index]
        buckets[index] = if (previous < 0) {
            argb
        } else {
            // Running mean inside the bucket, weighted the same way.
            val blend = weight / (weights[index])
            blendColors(previous, argb, blend)
        }
    }

    /**
     * Pulls [argb] into a range a seed colour can be: enough chroma to read as a colour, and a tone
     * that is neither black nor white. Null only when the bucket mean really is grey, which means
     * the hue the bucket was built on never carried any colour to begin with.
     */
    private fun normalize(argb: Int): Int? {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(argb, hsv)
        if (hsv[1] < GREY_SATURATION) return null
        hsv[1] = hsv[1].coerceIn(SEED_MIN_SATURATION, SEED_MAX_SATURATION)
        hsv[2] = hsv[2].coerceIn(SEED_MIN_VALUE, SEED_MAX_VALUE)
        return android.graphics.Color.HSVToColor(hsv)
    }

    private fun blendColors(a: Int, b: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inverse = 1f - t
        val alpha = ((a ushr 24 and 0xFF) * inverse + (b ushr 24 and 0xFF) * t).toInt()
        val red = ((a ushr 16 and 0xFF) * inverse + (b ushr 16 and 0xFF) * t).toInt()
        val green = ((a ushr 8 and 0xFF) * inverse + (b ushr 8 and 0xFF) * t).toInt()
        val blue = ((a and 0xFF) * inverse + (b and 0xFF) * t).toInt()
        return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
    }

    private const val SAMPLE_EDGE = 96
    private const val SCAN_EDGE = 48
    private const val HUE_BUCKETS = 36
    private const val MIN_ALPHA = 0x80
    private const val MIN_SATURATION = 0.12f
    private const val MIN_VALUE = 0.15f
    /** A bucket mean below this really is grey, so there is no seed colour to hand back. */
    private const val GREY_SATURATION = 0.08f
    private const val SEED_MIN_SATURATION = 0.30f
    private const val SEED_MAX_SATURATION = 0.85f
    private const val SEED_MIN_VALUE = 0.45f
    private const val SEED_MAX_VALUE = 0.80f
}

/**
 * The seed colour Monet should use in the polished build: the home picture's own, or null when no
 * picture is set (or it carries no colour), in which case the caller keeps the system Monet colour.
 *
 * Re-read whenever the picture changes, so replacing it re-seeds the palette without a restart.
 */
@Composable
fun rememberWallpaperSeedColor(): Color? {
    val context = LocalContext.current
    val version = HomeWallpaperStore.version
    return remember(context, version) {
        WallpaperPalette.seedColor(HomeWallpaperStore.file(context))
    }
}

/**
 * 二级页面背景的 seed 颜色。
 *
 * 二级页有自己的一张壁纸时，莫奈配色应当跟这张图走，而不是继续沿用主页壁纸的色调。
 * 没有设置二级壁纸或图本身是灰色时返回 null，调用方保持原有配色。
 */
@Composable
fun rememberSecondaryWallpaperSeedColor(): Color? {
    val context = LocalContext.current
    val version = SecondaryWallpaperStore.version
    return remember(context, version) {
        WallpaperPalette.seedColor(SecondaryWallpaperStore.file(context))
    }
}
