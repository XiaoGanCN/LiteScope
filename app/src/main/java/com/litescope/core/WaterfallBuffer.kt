package com.litescope.core

import com.litescope.dsp.Colormap
import com.litescope.dsp.Colormaps
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Bounded, timestamped dB history. Each immutable row is a fixed-duration time bucket containing
 * the peak of ALL FFT frames in that bucket. No colours, screen coordinates or estimated frame
 * rates are stored here. Readers take a small snapshot of row references, never a mutable bitmap.
 */
class WaterfallBuffer {
    data class Row(val bucket: Long, val db: FloatArray)
    data class Snapshot(
        val bins: Int, val binHz: Float, val rowsPerSecond: Double,
        val timeSeconds: Double, val rows: List<Row>, val revision: Long
    )

    @Volatile var bins: Int = 0
        private set
    @Volatile var rows: Int = 0
        private set
    @Volatile var binHz: Float = 0f
        private set
    private var rate = 30.0
    private var ring = arrayOfNulls<Row>(0)
    private var next = 0
    private var size = 0
    private var latestTime = Double.NaN
    private var revision = 0L
    val hasData: Boolean @Synchronized get() = size > 0

    @Synchronized
    fun configure(bins: Int, maxRows: Int, binHz: Float = 1f, rowsPerSecond: Float = 30f) {
        val b = bins.coerceIn(8, 8192)
        val r = maxRows.coerceIn(8, 16384)
        val hz = binHz.coerceAtLeast(0.0001f)
        val fps = rowsPerSecond.coerceIn(0.1f, 120f).toDouble()
        if (b == this.bins && r == rows && hz == this.binHz && fps == rate) return
        this.bins = b
        rows = r
        this.binHz = hz
        rate = fps
        ring = arrayOfNulls(r)
        clear()
    }

    @Synchronized fun clear() {
        ring.fill(null)
        next = 0
        size = 0
        latestTime = Double.NaN
        revision++
    }

    @Synchronized fun release() {
        clear()
        ring = emptyArray()
        bins = 0
        rows = 0
    }

    /** Compatibility for callers supplying synthetic rows. Levels are deliberately NOT baked in. */
    @Suppress("UNUSED_PARAMETER")
    @Synchronized fun push(db: FloatArray, count: Int, floorDb: Float, topDb: Float) {
        append(db, count, if (latestTime.isNaN()) 0.0 else latestTime + 1.0 / rate)
    }

    @Synchronized
    fun append(db: FloatArray, count: Int, timeSeconds: Double) {
        if (bins == 0 || rows == 0 || count < bins || db.size < bins || !timeSeconds.isFinite()) return
        // A new capture epoch must never mix with the previous timeline.
        if (latestTime.isFinite() && timeSeconds < latestTime - 0.000001) clear()
        val bucket = floor(timeSeconds * rate + 1e-7).toLong()
        val previousIndex = (next - 1 + rows) % rows
        val previous = if (size > 0) ring[previousIndex] else null
        val values = FloatArray(bins)
        if (previous != null && previous.bucket == bucket) {
            val prevDb = previous.db
            for (i in 0 until bins) {
                val raw = db[i]
                val v = if (raw.isFinite()) raw else -200f
                val p = prevDb[i]
                values[i] = if (v > p) v else p
            }
        } else {
            for (i in 0 until bins) {
                val raw = db[i]
                values[i] = if (raw.isFinite()) raw else -200f
            }
        }
        val row = Row(bucket, values)
        if (previous?.bucket == bucket) {
            ring[previousIndex] = row
        } else {
            ring[next] = row
            next = (next + 1) % rows
            size = (size + 1).coerceAtMost(rows)
        }
        latestTime = timeSeconds
        revision++
    }

    /** The arrays referenced by a snapshot are immutable; projection runs outside the writer lock. */
    @Synchronized fun snapshot(): Snapshot {
        val ordered = ArrayList<Row>(size)
        val first = (next - size + rows.coerceAtLeast(1)) % rows.coerceAtLeast(1)
        repeat(size) { ring[(first + it) % rows]?.let(ordered::add) }
        return Snapshot(bins, binHz, rate, latestTime, ordered, revision)
    }

    /**
     * Rasterizes at physical pixel resolution. Reduce dB peaks before colour mapping, never RGB.
     * Time gaps/startup remain transparent. Magnification interpolates dB between bin centres;
     * minification preserves every covered bin peak, including one-bin tones.
     */
    class Rasterizer {
        private var hasKey = false
        private var keyRevision = 0L
        private var keyWidth = 0
        private var keyHeight = 0
        private var keyHistory = 0f
        private var keyNewestOnTop = false
        private var keyFloorDb = 0f
        private var keyTopDb = 0f
        private var keyColormap: Colormap? = null
        private var keyBinHz = 0f
        private var keyBins = 0

        private var pixels = IntArray(0)
        private var reduced = FloatArray(0)
        private var edges = FloatArray(0)
        private var colorRow = IntArray(0)
        private var starts = IntArray(0)
        private var ends = IntArray(0)
        private var interpLo = IntArray(0)
        private var interpHi = IntArray(0)
        private var interpFrac = FloatArray(0)
        private var inBand = BooleanArray(0)
        private var mapValid = false
        private var mapBinHz = 0f
        private var mapBins = 0

        /** True when the most recent [render] call actually modified the returned pixel array. */
        var lastRenderChanged: Boolean = true
            private set

        fun render(
            snapshot: Snapshot, width: Int, height: Int, frequencyEdges: FloatArray,
            historySeconds: Float, newestOnTop: Boolean, floorDb: Float, topDb: Float,
            colormap: Colormap
        ): IntArray {
            require(width > 0 && height > 0 && frequencyEdges.size == width + 1)
            val edgesSame = edges.size == frequencyEdges.size && edges.contentEquals(frequencyEdges)
            if (hasKey &&
                keyRevision == snapshot.revision &&
                keyWidth == width &&
                keyHeight == height &&
                keyHistory == historySeconds &&
                keyNewestOnTop == newestOnTop &&
                keyFloorDb == floorDb &&
                keyTopDb == topDb &&
                keyColormap == colormap &&
                keyBinHz == snapshot.binHz &&
                keyBins == snapshot.bins &&
                edgesSame
            ) {
                lastRenderChanged = false
                return pixels
            }
            hasKey = true
            keyRevision = snapshot.revision
            keyWidth = width
            keyHeight = height
            keyHistory = historySeconds
            keyNewestOnTop = newestOnTop
            keyFloorDb = floorDb
            keyTopDb = topDb
            keyColormap = colormap
            keyBinHz = snapshot.binHz
            keyBins = snapshot.bins
            lastRenderChanged = true

            if (!edgesSame) {
                if (edges.size != frequencyEdges.size) edges = frequencyEdges.copyOf()
                else frequencyEdges.copyInto(edges)
                mapValid = false
            }
            if (pixels.size != width * height) pixels = IntArray(width * height)
            pixels.fill(0)
            val rows = snapshot.rows
            val bins = snapshot.bins
            if (rows.isEmpty() || bins <= 0 || historySeconds <= 0f) return pixels
            if (reduced.size != bins) reduced = FloatArray(bins)
            if (colorRow.size != width) colorRow = IntArray(width)
            if (!mapValid || starts.size != width || mapBinHz != snapshot.binHz || mapBins != bins) {
                if (starts.size != width) {
                    starts = IntArray(width)
                    ends = IntArray(width)
                    interpLo = IntArray(width)
                    interpHi = IntArray(width)
                    interpFrac = FloatArray(width)
                    inBand = BooleanArray(width)
                }
                val invBinHz = 1f / snapshot.binHz
                val maxEdgeHz = (bins - 0.5f) * snapshot.binHz
                val maxBinF = (bins - 1).toFloat()
                for (x in 0 until width) {
                    val e0 = edges[x]
                    val e1 = edges[x + 1]
                    val valid = e1 >= 0f && e0 <= maxEdgeHz
                    inBand[x] = valid
                    if (!valid) continue
                    // Bins are samples at k*binHz; include centres in each screen footprint.
                    val s = ceil(e0 * invBinHz).toInt().coerceIn(0, bins)
                    val e = floor(e1 * invBinHz).toInt().coerceIn(-1, bins - 1)
                    starts[x] = s
                    ends[x] = e
                    if (e < s) {
                        val bin = ((e0 + e1) * 0.5f * invBinHz).coerceIn(0f, maxBinF)
                        val lo = bin.toInt()
                        val hi = (lo + 1).coerceAtMost(bins - 1)
                        interpLo[x] = lo
                        interpHi[x] = hi
                        interpFrac[x] = bin - lo
                    }
                }
                mapBinHz = snapshot.binHz
                mapBins = bins
                mapValid = true
            }
            val lut = Colormaps.lut(colormap)
            val lutMax = (lut.size - 1).toFloat()
            val invRange = lutMax / (topDb - floorDb).coerceAtLeast(1f)
            val bucketSeconds = 1.0 / snapshot.rowsPerSecond
            // Anchor to the actual audio time, not an EMA of the processing frame rate.
            val end = (rows.last().bucket + 1) * bucketSeconds
            val begin = end - historySeconds
            val rowCount = rows.size
            val timeStep = historySeconds.toDouble() / height
            var rowIndex = 0
            var previousStart = -1
            var previousEnd = -1
            for (oldestY in 0 until height) {
                val t0 = begin + oldestY * timeStep
                val t1 = begin + (oldestY + 1) * timeStep
                while (rowIndex < rowCount && (rows[rowIndex].bucket + 1) * bucketSeconds <= t0) {
                    rowIndex++
                }
                var endIndex = rowIndex
                while (endIndex < rowCount && rows[endIndex].bucket * bucketSeconds < t1) {
                    endIndex++
                }
                if (endIndex == rowIndex) continue
                val y = if (newestOnTop) height - 1 - oldestY else oldestY
                if (previousStart == rowIndex && previousEnd == endIndex) {
                    colorRow.copyInto(pixels, y * width)
                    continue
                }
                previousStart = rowIndex
                previousEnd = endIndex
                val sourceDb: FloatArray
                if (endIndex == rowIndex + 1) {
                    sourceDb = rows[rowIndex].db
                } else {
                    val firstDb = rows[rowIndex].db
                    System.arraycopy(firstDb, 0, reduced, 0, bins)
                    for (i in rowIndex + 1 until endIndex) {
                        val rowDb = rows[i].db
                        for (b in 0 until bins) {
                            val v = rowDb[b]
                            if (v > reduced[b]) reduced[b] = v
                        }
                    }
                    sourceDb = reduced
                }
                for (x in 0 until width) {
                    if (!inBand[x]) {
                        colorRow[x] = 0
                        continue
                    }
                    val s = starts[x]
                    val e = ends[x]
                    val value: Float
                    if (e >= s) {
                        var m = sourceDb[s]
                        var b = s + 1
                        while (b <= e) {
                            val v = sourceDb[b]
                            if (v > m) m = v
                            b++
                        }
                        value = m
                    } else {
                        val lo = interpLo[x]
                        val v0 = sourceDb[lo]
                        value = v0 + (sourceDb[interpHi[x]] - v0) * interpFrac[x]
                    }
                    val scaled = (value - floorDb) * invRange
                    val level = when {
                        scaled <= 0f -> 0
                        scaled >= lutMax -> lut.size - 1
                        else -> (scaled + 0.5f).toInt()
                    }
                    colorRow[x] = lut[level]
                }
                colorRow.copyInto(pixels, y * width)
            }
            return pixels
        }
    }
}
