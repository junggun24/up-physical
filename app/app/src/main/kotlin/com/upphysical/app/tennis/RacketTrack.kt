package com.upphysical.app.tennis

import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.motion.MotionFrameSource
import java.io.DataInput
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.hypot
import kotlinx.serialization.Serializable

@Serializable
internal data class RacketObservation(
    val positionUs: Long, val wristIndex: Int, val gripX: Float, val gripY: Float,
    val headX: Float, val headY: Float, val confidence: Float, val interpolated: Boolean = false,
) {
    fun valid(durationUs: Long) = positionUs in 0..durationUs && wristIndex in 15..16 &&
        gripX in 0f..1f && gripY in 0f..1f && headX in 0f..1f && headY in 0f..1f && confidence in 0f..1f
}

internal data class RacketTrackIdentity(val generation: String, val sourceSha256: String, val offsetUs: Long, val durationUs: Long)
internal const val RACKET_TRACK_FILE = "racket-motion-v3.bin"
private const val LEGACY_RACKET_TRACK_FILE = "racket-motion-v2.bin"
private const val MAGIC = 0x52414331
private const val RECORD_BYTES = 32L
private const val PAGE_SIZE = 256
internal const val RACKET_EVIDENCE_GAP_US = 100_000L

/** Only neighboring observations of the same hand can support a brief gap on playback. */
internal class RacketTrack internal constructor(
    private val file: File, val width: Int, val height: Int, val count: Int, private val durationUs: Long,
    private val start: Long, private val pageStarts: LongArray,
) {
    val usesCurrentDetector get() = file.name == RACKET_TRACK_FILE
    private var loadedPage = -1
    private var samples = emptyList<RacketObservation>()
    private fun load(page: Int) {
        if (page == loadedPage) return
        val first = page * PAGE_SIZE
        // Include the next page's first record for interpolation across a boundary.
        val loaded = RandomAccessFile(file, "r").use { reader ->
            reader.seek(start + first * RECORD_BYTES)
            val size = minOf(PAGE_SIZE + 1, count - first)
            val bytes = ByteArray(size * RECORD_BYTES.toInt())
            reader.readFully(bytes)
            DataInputStream(bytes.inputStream()).use { pageInput ->
                List(size) { pageInput.readObservation().also { require(it.valid(durationUs)) } }
            }
        }
        check(loaded.zipWithNext().all { (a, b) -> b.positionUs > a.positionUs })
        samples = loaded
        loadedPage = page
    }

    @Synchronized fun observationAtIndex(index: Int): RacketObservation {
        require(index in 0 until count)
        load(index / PAGE_SIZE)
        return samples[index % PAGE_SIZE]
    }

    @Synchronized internal fun indexAtOrBefore(positionUs: Long): Int {
        if (pageStarts.isEmpty() || positionUs < pageStarts.first()) return -1
        val page = pageStarts.binarySearch(positionUs)
        val ordinal = if (page < 0) -page - 2 else page
        load(ordinal)
        val found = samples.binarySearchBy(positionUs) { it.positionUs }
        return ordinal * PAGE_SIZE + if (found >= 0) found else -found - 2
    }

    @Synchronized fun at(positionUs: Long): RacketObservation? {
        if (positionUs !in 0..durationUs) return null
        val index = indexAtOrBefore(positionUs)
        if (index < 0) return null
        val left = observationAtIndex(index)
        if (left.positionUs == positionUs) return left
        if (index + 1 >= count) return null
        val right = observationAtIndex(index + 1)
        if (right.positionUs - left.positionUs > 85_000 || !compatible(left, right, width, height)) return null
        val t = (positionUs - left.positionUs).toFloat() / (right.positionUs - left.positionUs)
        fun mix(a: Float, b: Float) = a + (b - a) * t
        return RacketObservation(positionUs, left.wristIndex, mix(left.gripX, right.gripX), mix(left.gripY, right.gripY),
            mix(left.headX, right.headX), mix(left.headY, right.headY), minOf(left.confidence, right.confidence), true)
    }
}

internal fun compatible(a: RacketObservation, b: RacketObservation, width: Int, height: Int): Boolean {
    if (a.wristIndex != b.wristIndex) return false
    val ax = (a.headX-a.gripX)*width
    val ay = (a.headY-a.gripY)*height
    val bx = (b.headX-b.gripX)*width
    val by = (b.headY-b.gripY)*height
    val al = hypot(ax,ay)
    val bl = hypot(bx,by)
    return minOf(al,bl) > 0f && maxOf(al,bl) <= minOf(al,bl) * 3f &&
        ax*bx + ay*by >= -.25f * al*bl && hypot((a.gripX-b.gripX)*width,(a.gripY-b.gripY)*height) <= maxOf(al,bl)*1.7f
}

/** A lone box with no corroborating observation cannot become a persistent racket track. */
internal class RacketEvidenceFilter(private val width: Int, private val height: Int, private val emit: (RacketObservation) -> Unit) {
    private var previous: RacketObservation? = null
    private var supported = false
    fun accept(current: RacketObservation) {
        val last = previous
        val pair = last != null && current.positionUs-last.positionUs in 1..RACKET_EVIDENCE_GAP_US && compatible(last, current, width, height)
        if (last != null && (supported || pair)) emit(last)
        previous = current
        supported = pair
    }
    fun advance(positionUs: Long) {
        val last = previous ?: return
        if (positionUs - last.positionUs > RACKET_EVIDENCE_GAP_US) finish()
    }
    fun finish() {
        if (supported) previous?.let(emit)
        previous = null
        supported = false
    }
}

private fun DataInput.readObservation() =
    RacketObservation(readLong(), readInt(), readFloat(), readFloat(), readFloat(), readFloat(), readFloat())

internal fun OpenedMotionArtifact.racketIdentity(offsetUs: Long) =
    RacketTrackIdentity(generationDirectory.name, index.sourceSha256, offsetUs, durationUs)

internal fun cachedRacketTrack(preview: MotionFrameSource, offsetUs: Long): RacketTrack? =
    (preview as? OpenedMotionArtifact)?.let { openRacketTrack(it.generationDirectory, it.racketIdentity(offsetUs)) }

internal fun openRacketTrack(directory: File, identity: RacketTrackIdentity, includeLegacy: Boolean = true): RacketTrack? =
    readRacketTrack(File(directory, RACKET_TRACK_FILE), directory, identity)
        ?: if (includeLegacy) readRacketTrack(File(directory, LEGACY_RACKET_TRACK_FILE), directory, identity) else null

private fun readRacketTrack(file: File, directory: File, identity: RacketTrackIdentity): RacketTrack? {
    if (!file.isFile || file.canonicalFile.parentFile != directory.canonicalFile) return null
    return try {
        RandomAccessFile(file, "r").use { reader ->
            if (reader.readInt() != MAGIC || reader.readUTF() != identity.generation || reader.readUTF() != identity.sourceSha256 ||
                reader.readLong() != identity.offsetUs || reader.readLong() != identity.durationUs) return null
            val width = reader.readInt()
            val height = reader.readInt()
            val count = reader.readInt()
            val start = reader.filePointer
            if (width <= 0 || height <= 0 || count < 0 || count.toLong() > 2 + identity.durationUs/16_000 ||
                file.length()-start != count*RECORD_BYTES) return null
            val starts = LongArray(if (count == 0) 0 else 1 + (count-1)/PAGE_SIZE) { page ->
                reader.seek(start + page.toLong()*PAGE_SIZE*RECORD_BYTES)
                reader.readLong()
            }
            if (starts.indices.any { starts[it] !in 0..identity.durationUs || (it > 0 && starts[it] <= starts[it-1]) }) return null
            RacketTrack(file, width, height, count, identity.durationUs, start, starts)
        }
    } catch (_: java.io.IOException) { null }
}

internal inline fun writeRacketTrack(directory: File, identity: RacketTrackIdentity, width: Int, height: Int,
    collect: ((RacketObservation) -> Unit) -> Unit) {
    require(width > 0 && height > 0)
    val scratch = File.createTempFile("racket-motion-", ".tmp", directory)
    try {
        var count = 0
        val countPosition = DataOutputStream(scratch.outputStream().buffered()).use { writer ->
            writer.writeInt(MAGIC)
            writer.writeUTF(identity.generation)
            writer.writeUTF(identity.sourceSha256)
            writer.writeLong(identity.offsetUs)
            writer.writeLong(identity.durationUs)
            writer.writeInt(width)
            writer.writeInt(height)
            val countOffset = writer.size().toLong()
            writer.writeInt(0)
            var previous = -1L
            collect { point ->
                require(point.valid(identity.durationUs) && point.positionUs > previous && !point.interpolated)
                writer.writeLong(point.positionUs)
                writer.writeInt(point.wristIndex)
                writer.writeFloat(point.gripX)
                writer.writeFloat(point.gripY)
                writer.writeFloat(point.headX)
                writer.writeFloat(point.headY)
                writer.writeFloat(point.confidence)
                previous = point.positionUs
                count++
            }
            countOffset
        }
        RandomAccessFile(scratch, "rw").use { header ->
            header.seek(countPosition)
            header.writeInt(count)
            header.fd.sync()
        }
        Files.move(scratch.toPath(), File(directory, RACKET_TRACK_FILE).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally { scratch.delete() }
}
