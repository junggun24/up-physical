package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.Log
import kotlinx.coroutines.CancellationException
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.visibleInSource
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt

/** Independent still-image pass on the current pixels after a brief dropout. No temporal prior is fed to the model. */
internal class FocusedPoseDetector(context: Context, private val profile: PoseTiming? = null) : AutoCloseable {
    private val full = StillPoseSession(context, POSE_MODEL_ASSET, 1.65f, 5f)
    private val heavy = StillPoseSession(context, HEAVY_POSE_ASSET, 1.30f, 4f)
    private val oriented = StillPoseSession(context, HEAVY_POSE_ASSET, 1.30f, 4f, maxPeople = 1)

    fun refineMeasuredArms(detail: () -> Bitmap, person: PersonTarget, raw: MotionFrame): MotionFrame {
        if (!needsArmRefinement(raw)) return raw
        val bitmap = detail()
        fun refine(session: StillPoseSession, frame: MotionFrame): MotionFrame {
            val fresh = session.observe(bitmap, person, person.anchorUs, frame.timestampUs) ?: return frame
            if (colorDifference(fresh.target.upperColor, person.upperColor) > .24f ||
                colorDifference(fresh.target.lowerColor, person.lowerColor) > .24f) return frame
            val aspect = bitmap.width.toDouble() / bitmap.height
            val result = refineArms(frame, fresh.pose, aspect)
            return if (session === heavy) recoverIndependentHands(result, fresh.pose, aspect) else result
        }
        val first = profile.time(PoseStage.FOCUSED_FULL) { refine(full, raw) }
        if (first.visibleInSource(15) && first.visibleInSource(16)) return first
        return profile.time(PoseStage.FOCUSED_HEAVY) { refine(heavy, first) }
    }

    fun observe(bitmap: Bitmap, recent: PersonTarget, sourceUs: Long, clipUs: Long) =
        profile.time(PoseStage.FOCUSED_FULL) { full.observe(bitmap, recent, sourceUs, clipUs) }

    fun observeSelectedDistant(bitmap: Bitmap, recent: PersonTarget, sourceUs: Long, clipUs: Long,
        torsoOnly: Boolean = false) =
        profile.time(PoseStage.FOCUSED_FULL) {
            full.observe(bitmap,recent,sourceUs,clipUs,maxTorsoLogRatio=.50f,maxCropShift=.85f,
                narrowTorsoCrop=torsoOnly)
        }

    fun observeDistantAthlete(bitmap: Bitmap, recent: PersonTarget, sourceUs: Long, clipUs: Long) =
        profile.time(PoseStage.FOCUSED_HEAVY) {
            heavy.observe(bitmap, recent, sourceUs, clipUs, maxTorsoLogRatio = .40f, wideContext = true)
        }

    fun observeUpright(bitmap: Bitmap, reference: PoseObservation, sourceUs: Long, clipUs: Long): PoseObservation? =
        profile.time(PoseStage.FOCUSED_HEAVY) {
            val recent = reference.target
            oriented.observeRotated(bitmap,recent,sourceUs,clipUs,180)
                ?: oriented.observeRotated(bitmap,recent,sourceUs,clipUs,90)
                ?: listOf(-150,150,-60).firstNotNullOfOrNull { degrees ->
                    oriented.observeRotated(bitmap,recent,sourceUs,clipUs,degrees)?.takeIf { candidate ->
                        retainsVisibleShoe(reference,candidate)
                    }
                }
        }

    // The picker checks joint agreement after this read. A partial frame estimate
    // can have underestimated the torso width or height before the tighter crop.
    fun observeForPicker(bitmap: Bitmap, target: PersonTarget, sourceUs: Long) =
        full.observe(bitmap, target, sourceUs, sourceUs, maxTorsoLogRatio = .42f)

    override fun close() {
        try { oriented.close() } finally {
            try { heavy.close() } finally { full.close() }
        }
    }
}

private class StillPoseSession(
    private val context: Context,
    private val asset: String,
    private val bodyScale: Float,
    private val torsoScale: Float,
    private val maxPeople: Int = MAX_TRACKED_PEOPLE,
) : AutoCloseable {
    private var detector: PoseLandmarker? = null
    private var unavailable = false

    private inline fun <T> withDetection(bitmap: Bitmap, read: (PoseLandmarkerResult) -> T): T {
        val pose = detector ?: PoseLandmarker.createFromOptions(context, PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(asset).build())
            .setRunningMode(RunningMode.IMAGE).setNumPoses(maxPeople).build()).also { detector = it }
        val image = BitmapImageBuilder(bitmap).build()
        return try { read(pose.detect(image)) } finally { image.close() }
    }

    fun observeRotated(bitmap: Bitmap,recent: PersonTarget,sourceUs: Long,clipUs: Long,degrees: Int): PoseObservation? {
        if (unavailable) return null
        if (recent.torso == null) return null
        val matrix = Matrix().apply { setRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
        return try {
            withDetection(rotated) { result ->
                val (index,candidate) = indexedPersonTargets(result,rotated,sourceUs).singleOrNull() ?: return null
                if (degrees!=180 && degrees!=90) {
                    val restored = unrotateTilt(motionFrame(result,index,clipUs),candidate,bitmap,rotated,matrix) ?: return null
                    return restored.takeIf { matchesUpright(recent,it.target) && hasUprightSupport(it.pose) }
                }
                val torso = candidate.torso ?: return null
                val mapped = if (degrees==180) candidate.copy(left=1-candidate.right,right=1-candidate.left,
                    top=1-candidate.bottom,bottom=1-candidate.top,torso=torso.copy(x=1-torso.x,y=1-torso.y)) else
                    candidate.copy(left=candidate.top,right=candidate.bottom,top=1-candidate.right,bottom=1-candidate.left,
                        torso=PersonTorso(torso.y,1-torso.x,torso.spanY,torso.spanX))
                if (!matchesUpright(recent,mapped)) return null
                val pose = motionFrame(result,index,clipUs)
                val screen = pose.imageLandmarks?.map { p -> if (degrees==180) p.copy(x=1-p.x,y=1-p.y)
                    else p.copy(x=p.y,y=1-p.x,z=p.z*rotated.width/bitmap.width) } ?: return null
                val world = pose.landmarks?.map { p -> if (degrees==180) p.copy(x=-p.x,y=-p.y) else p.copy(x=p.y,y=-p.x) }
                val measurement = pose.copy(landmarks=world,imageLandmarks=screen)
                if (hasUprightSupport(measurement)) PoseObservation(mapped,measurement) else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RuntimeException) {
            unavailable = true
            Log.w("UpPhysicalAnalysis","Rotated pose retry unavailable for this analysis",failure)
            null
        } finally { if (rotated !== bitmap) rotated.recycle() }
    }

    private fun matchesUpright(recent: PersonTarget, mapped: PersonTarget): Boolean {
        val prior = recent.torso ?: return false
        val body = mapped.torso ?: return false
        return hypot((body.x-prior.x)/prior.spanX,(body.y-prior.y)/prior.spanY) <= .70f &&
            abs(ln(body.spanY/prior.spanY)) <= .43f &&
            colorDifference(recent.upperColor,mapped.upperColor)+colorDifference(recent.lowerColor,mapped.lowerColor) <= .53f
    }

    private fun unrotateTilt(pose: MotionFrame,target: PersonTarget,original: Bitmap,rotated: Bitmap,
        rotation: Matrix): PoseObservation? {
        val image = pose.imageLandmarks ?: return null
        val world = pose.landmarks ?: return null
        val torso = target.torso ?: return null
        val bounds = RectF(0f,0f,original.width.toFloat(),original.height.toFloat())
        rotation.mapRect(bounds)
        val inverse = Matrix()
        if (!rotation.invert(inverse)) return null
        val scaleZ = rotated.width.toDouble()/original.width
        fun screenPoint(x: Double,y: Double): Pair<Float,Float> {
            val p = floatArrayOf((x*rotated.width).toFloat()+bounds.left,(y*rotated.height).toFloat()+bounds.top)
            inverse.mapPoints(p)
            return p[0]/original.width to p[1]/original.height
        }
        val restored = image.map { p ->
            val (x,y) = screenPoint(p.x,p.y)
            p.copy(x=x.toDouble(),y=y.toDouble(),z=p.z*scaleZ)
        }
        val restoredWorld = world.map { p ->
            val v = floatArrayOf(p.x.toFloat(),p.y.toFloat())
            inverse.mapVectors(v)
            p.copy(x=v[0].toDouble(),y=v[1].toDouble())
        }
        val (x,y) = screenPoint(torso.x.toDouble(),torso.y.toDouble())
        if (x !in 0f..1f || y !in 0f..1f) return null
        val visible = restored.filter { it.visibility>=.35 }
        val left = visible.minOf { it.x }.coerceIn(0.0,1.0)
        val right = visible.maxOf { it.x }.coerceIn(0.0,1.0)
        val top = visible.minOf { it.y }.coerceIn(0.0,1.0)
        val bottom = visible.maxOf { it.y }.coerceIn(0.0,1.0)
        if (right-left < .008 || bottom-top < .02) return null
        val mapped = target.copy(left=left.toFloat(),right=right.toFloat(),top=top.toFloat(),bottom=bottom.toFloat(),
            torso=PersonTorso(x,y,torso.spanX*rotated.width/original.width,torso.spanY*rotated.height/original.height))
        return PoseObservation(mapped,pose.copy(landmarks=restoredWorld,imageLandmarks=restored))
    }

    fun observe(bitmap: Bitmap, recent: PersonTarget, sourceUs: Long, clipUs: Long,
        maxTorsoLogRatio: Float = .30f, wideContext: Boolean = false, maxCropShift: Float = .60f,
        narrowTorsoCrop: Boolean = false): PoseObservation? {
        if (unavailable) return null
        return try {
            readCurrentFrame(bitmap, recent, sourceUs, clipUs, maxTorsoLogRatio, wideContext, maxCropShift,narrowTorsoCrop)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RuntimeException) {
            unavailable = true
            Log.w("UpPhysicalAnalysis", "Focused pose retry unavailable for this analysis", failure)
            null
        }
    }

    private fun readCurrentFrame(bitmap: Bitmap, recent: PersonTarget, sourceUs: Long, clipUs: Long,
        maxTorsoLogRatio: Float, wideContext: Boolean, maxCropShift: Float,narrowTorsoCrop: Boolean): PoseObservation? {
        val core = recent.torso ?: return null
        val w = bitmap.width
        val h = bitmap.height
        val side = maxOf(recent.width * w * bodyScale, recent.height * h * bodyScale, core.spanY * h * torsoScale).roundToInt()
        val halfWidth = if (narrowTorsoCrop) maxOf(.90f*recent.width*w,1.12f*core.spanX*w) else side/2f
        val halfHeight = if (narrowTorsoCrop) maxOf(1.25f*recent.height*h,2.3f*core.spanY*h) else side/2f
        val left = if (wideContext) 0 else (core.x*w-halfWidth).roundToInt().coerceAtLeast(0)
        val top = if (wideContext) 0 else (core.y*h-halfHeight).roundToInt().coerceAtLeast(0)
        val right = if (wideContext) w else (core.x*w+halfWidth).roundToInt().coerceAtMost(w)
        val bottom = if (wideContext) h else (core.y*h+halfHeight).roundToInt().coerceAtMost(h)
        if (right - left < 32 || bottom - top < 32 ||
            asset == POSE_MODEL_ASSET && right - left == w && bottom - top == h) return null
        val boxWidth = right - left
        val boxHeight = bottom - top
        val magnification = 1280f / maxOf(w,h)
        val crop = if (wideContext && magnification > 1f) {
            Bitmap.createScaledBitmap(bitmap, (w*magnification).roundToInt(), (h*magnification).roundToInt(), true)
        } else Bitmap.createBitmap(bitmap, left, top, boxWidth, boxHeight)
        try {
            return withDetection(crop) { result ->
                if (!wideContext && result.landmarks().size != 1) return null
                fun x(value: Float) = (left + value * boxWidth) / w
                fun y(value: Float) = (top + value * boxHeight) / h
                val (index, target) = indexedPersonTargets(result, crop, sourceUs).mapNotNull { (id, candidate) ->
                    val measured = candidate.torso ?: return@mapNotNull null
                    val torso = PersonTorso(x(measured.x), y(measured.y), measured.spanX * boxWidth / w, measured.spanY * boxHeight / h)
                    val shiftLimit = if (wideContext) .46f else maxCropShift
                    if (hypot((torso.x - core.x) / core.spanX, (torso.y - core.y) / core.spanY) > shiftLimit ||
                        abs(ln(torso.spanY / core.spanY)) > maxTorsoLogRatio) return@mapNotNull null
                    id to candidate.copy(left = x(candidate.left), right = x(candidate.right), top = y(candidate.top),
                        bottom = y(candidate.bottom), torso = torso)
                }.singleOrNull() ?: return null
                val frame = motionFrame(result, index, clipUs)
                val imagePose = frame.imageLandmarks?.map {
                    it.copy(x = (left + it.x * boxWidth) / w, y = (top + it.y * boxHeight) / h,
                        z = it.z * boxWidth / w)
                } ?: return null
                PoseObservation(target, frame.copy(imageLandmarks = imagePose))
            }
        } finally { if (crop !== bitmap) crop.recycle() }
    }

    override fun close() {
        try { detector?.close() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: RuntimeException) { Log.w("UpPhysicalAnalysis", "Focused pose cleanup failed", failure) }
    }
}

internal fun motionFrame(result: PoseLandmarkerResult, index: Int?, timestampUs: Long): MotionFrame {
    val world = index?.let { result.worldLandmarks().getOrNull(it) }
    val image = index?.let { result.landmarks().getOrNull(it) }
    if (world?.size != 33 || image?.size != 33) return MotionFrame(timestampUs, null)
    return MotionFrame(timestampUs, world.mapIndexed { i, p ->
        MotionLandmark(p.x().toDouble(), p.y().toDouble(), p.z().toDouble(), image[i].visibility().orElse(0f).toDouble())
    }, image.map { p -> MotionLandmark(p.x().toDouble(), p.y().toDouble(), p.z().toDouble(), p.visibility().orElse(0f).toDouble()) })
}
