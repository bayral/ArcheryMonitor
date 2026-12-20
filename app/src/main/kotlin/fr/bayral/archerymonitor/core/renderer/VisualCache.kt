package fr.bayral.archerymonitor.core.renderer

import android.graphics.Bitmap
import java.util.ArrayDeque

/**
 * Represents a composed replay frame with its capture timestamp in microseconds.
 */
data class CachedFrame(
    val bitmap: Bitmap,
    val timestampUs: Long
)

/**
 * VisualCache stores a fixed-size circular buffer of final composed Bitmaps with timestamps.
 * It uses a pool of reusable bitmaps to prevent memory pressure from constant allocations.
 */
class VisualCache(private val maxCapacity: Int = 300) {

    private val cache = ArrayDeque<CachedFrame>(maxCapacity)
    private val pool = ArrayDeque<Bitmap>(maxCapacity)

    /**
     * Obtains a bitmap from the pool if available, otherwise creates a new one.
     */
    @Synchronized
    fun getReusableBitmap(width: Int, height: Int): Bitmap {
        while (pool.isNotEmpty()) {
            val pooled = pool.poll()
            if (pooled != null && !pooled.isRecycled && pooled.width == width && pooled.height == height) {
                return pooled
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    @Synchronized
    fun addFrame(bitmap: Bitmap, timestampUs: Long = 0L) {
        if (cache.size >= maxCapacity) {
            val oldest = cache.removeFirst()
            pool.add(oldest.bitmap) // Move to pool for reuse
        }
        cache.addLast(CachedFrame(bitmap, timestampUs))
    }

    @Synchronized
    fun getFrameAt(index: Int): Bitmap? {
        return cache.elementAtOrNull(index)?.bitmap
    }

    @Synchronized
    fun getCachedFrameAt(index: Int): CachedFrame? {
        return cache.elementAtOrNull(index)
    }

    @Synchronized
    fun getAllBitmaps(): List<Bitmap> {
        return cache.map { it.bitmap }
    }

    @Synchronized
    fun clear() {
        while (cache.isNotEmpty()) {
            pool.add(cache.removeFirst().bitmap)
        }
    }

    val size: Int
        @Synchronized get() = cache.size
}
