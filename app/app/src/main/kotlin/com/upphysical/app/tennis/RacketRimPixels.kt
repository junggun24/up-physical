package com.upphysical.app.tennis

import android.graphics.Bitmap
import com.upphysical.motion.MotionLandmark
import kotlin.math.*

/** Map a square hand-region decoder output (or a full display frame on the fallback path) to the source. */
internal data class EquipmentRegion(val x: Int, val y: Int, val width: Int, val height: Int, val fullW: Int, val fullH: Int)

internal fun racketRimInImage(bitmap: Bitmap, region: EquipmentRegion, box: EquipmentBox?, points: List<MotionLandmark>?): RacketHeadEstimate? {
    if (box == null || points == null) return null
    val sx=bitmap.width.toDouble()/region.width
    val sy=bitmap.height.toDouble()/region.height
    fun px(normal: Double)=(normal*region.fullW-region.x)*sx
    fun py(normal: Double)=(normal*region.fullH-region.y)*sy
    val x=px(box.left.toDouble()); val y=py(box.top.toDouble())
    val right=px(box.right.toDouble()); val bottom=py(box.bottom.toDouble())
    val diagonal=hypot(right-x,bottom-y)
    if (diagonal<15) return null
    val pad=max(6.0,diagonal*.10)
    val left=floor(x-pad).toInt().coerceIn(0,bitmap.width)
    val top=floor(y-pad).toInt().coerceIn(0,bitmap.height)
    val w=ceil(right+pad).toInt().coerceAtMost(bitmap.width)-left
    val h=ceil(bottom+pad).toInt().coerceAtMost(bitmap.height)-top
    if (w<12 || h<12) return null
    val patch=Bitmap.createBitmap(bitmap,left,top,w,h)
    val factor=min(1.0,144.0/max(w,h))
    val sample=if (factor<1) Bitmap.createScaledBitmap(patch,max(1,(w*factor).roundToInt()),max(1,(h*factor).roundToInt()),true) else patch
    try {
        val fx=sample.width.toDouble()/w; val fy=sample.height.toDouble()/h
        val hands=(15..16).mapNotNull { i ->
            val p=points[i]
            if(p.visibility<.60 || p.x !in 0.0..1.0 || p.y !in 0.0..1.0) null
            else RimGrip(i,(px(p.x)-left)*fx,(py(p.y)-top)*fy)
        }
        val gray=IntArray(sample.width*sample.height)
        sample.getPixels(gray,0,sample.width,0,0,sample.width,sample.height)
        for(i in gray.indices) {
            val c=gray[i]
            gray[i]=(77*(c ushr 16 and 255)+150*(c ushr 8 and 255)+29*(c and 255))/256
        }
        val bounds=RimBounds((x-left)*fx,(y-top)*fy,(right-left)*fx,(bottom-top)*fy)
        val rim=fitRacketRim(gray,sample.width,sample.height,bounds,hands) ?: return null
        val headX=(((rim.x/fx+left)/sx+region.x)/region.fullW).toFloat()
        val headY=(((rim.y/fy+top)/sy+region.y)/region.fullH).toFloat()
        if(headX !in 0f..1f || headY !in 0f..1f) return null
        return RacketHeadEstimate(rim.hand,headX,headY)
    } finally {
        if(sample!==patch) sample.recycle()
        if(patch!==bitmap) patch.recycle()
    }
}
