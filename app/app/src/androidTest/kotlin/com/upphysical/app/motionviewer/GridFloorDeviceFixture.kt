package com.upphysical.app.motionviewer

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.view.WindowManager
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.pose.LocalMotionRepository
import com.upphysical.motion.*
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*

/** Bounded actual GPU states, explicitly synthetic poses where labeled. No extraction or storage
 * writes: the chosen saved source is read only. Uses the production Filament view and renderer. */
internal fun renderGridFloorFixture(context: Context,capture: String): String {
    val source=checkNotNull(LocalMotionRepository(context).openSaved(CaptureRepository(context).store.read(capture)))
    val bytes=context.assets.open("athlete.glb").use { it.readBytes() }
    val model=LandingRig.read(bytes)
    val planner=AthleteLandingPlanner.fromGlb(bytes,source)
    fun synthetic(lift:Double=0.0,raised:Boolean=false):AvatarPose {
        val root=Vec3(0.0,lift,0.0)
        val trunk=checkNotNull(segmentTransform(root,root+Vec3(0.0,.5,0.0),.18,.12,Vec3(1.0,0.0,0.0)))
        val segments=mutableListOf<AvatarSegment>()
        for((i,side) in listOf("Left","Right").withIndex()) {
            val hip=root+model.rest.getValue(side+"Thigh")
            val upper=if(raised && i==0)Vec3(.05,-.20,.35) else model.rest.getValue(side+"Shin")
            val lower=if(raised && i==0)Vec3(.04,-.35,-.10) else model.rest.getValue(side+"Foot")
            val knee=hip+upper;val ankle=knee+lower
            segments+=AvatarSegment(23+i,25+i,checkNotNull(segmentTransform(hip,knee,.06)))
            segments+=AvatarSegment(25+i,27+i,checkNotNull(segmentTransform(knee,ankle,.05)))
        }
        return AvatarPose(torso=trunk,pelvisFrame=trunk,segments=segments)
    }
    fun clearance(result:AthleteRetarget.Result):List<Double> {
        if(result.transforms.isEmpty())return emptyList()
        return listOf("Left","Right").mapIndexed { i,side ->
            val foot=checkNotNull(LandingChain.from(result.transforms,side)).foot
            model.soles[i].minOf { foot.point(it).y }-FloorGrid.Y
        }
    }
    val standing=synthetic();val raised=synthetic(raised=true);val jumped=synthetic(lift=.25)
    val base=clearance(model.retarget.evaluate(standing))
    val lifted=clearance(model.retarget.evaluate(jumped))
    val one=clearance(model.retarget.evaluate(raised))
    check((0..1).all { kotlin.math.abs(lifted[it]-base[it]-.25)<1e-5 })
    check(one[0]>base[0]+.1 && kotlin.math.abs(one[1]-base[1])<1e-5)
    val actualUs=4_500_000L
    val displayPose=source.viewerPoseAt(actualUs)
    val actual=displayPose.avatar
    val actualRig=planner.renderedAt(actualUs,displayPose).result
    val actualSupport=planner.supportWeightAt(actualUs)
    val actualGaps=clearance(actualRig)
    data class Case(val name:String,val pose:AvatarPose,val yaw:Float=0f,val pitch:Float=8f,val distance:Float=3.2f)
    val cases=listOf(Case("actual4500ms",actual),Case("synthetic-standing",standing),Case("synthetic-one-foot-raised",raised),
        Case("synthetic-jump-root-plus025m",jumped),Case("orbit-high",standing,55f,30f),Case("orbit-low",raised,-45f,-10f),
        Case("grid-without-body",AvatarPose()),Case("zoom-out",standing,distance=5.4f),Case("reset-default",standing),Case("reopened-standing",standing))
    val size=512
    val reader=ImageReader.newInstance(size,size,PixelFormat.RGBA_8888,3)
    reader.setOnImageAvailableListener({it.acquireLatestImage()?.close()},Handler(Looper.getMainLooper()))
    val display=checkNotNull(context.getSystemService(DisplayManager::class.java).createVirtualDisplay("up-grid-floor",size,size,160,
        reader.surface,DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY))
    var presentation:Presentation?=null;var view:AthleteSurfaceView?=null;var failure:String?=null
    fun open():AthleteSurfaceView=runBlocking(Dispatchers.Main) {
        val dialog=Presentation(context,display.display);presentation=dialog
        dialog.window!!.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        AthleteSurfaceView(dialog.context){failure=it}.also {
            view=it;dialog.setContentView(it);dialog.show();dialog.window!!.setLayout(size,size);it.onResume()
            withTimeout(8000){while(!it.isAvailable || it.width<=0 || it.presentedFrames==0L){check(failure==null){failure.orEmpty()};delay(8)}}
        }
    }
    fun close()=runBlocking(Dispatchers.Main) {
        view?.close();check(view?.floorState==null);presentation?.dismiss();view=null;presentation=null
    }
    val evidence=StringBuilder("name,floor_y,left_clearance,right_clearance,depth_write,depth_test,grid_entities,body_roi_pixels\n")
    val archive=File(context.cacheDir,"grid-floor-fixture-v2.zip")
    try {
        var active=open()
        val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        try { ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            var expected:FloorGridState?=null
            for(c in cases) {
                if(c.name=="reopened-standing"){close();active=open()}
                runBlocking(Dispatchers.Main) {
                    // Texture updates can acknowledge an in-flight initial empty frame. Drain
                    // startup in open(), then complete two explicitly requested presentations.
                    // Foreground pixels below independently reject a stale grid-only capture.
                    repeat(2) {
                        val count=active.presentedFrames
                        active.showCamera(c.yaw,c.pitch,c.distance)
                        if(c.name=="actual4500ms")active.showRigPose(c.pose,actualRig)
                        else active.showPose(c.pose)
                        withTimeout(8000){while(active.presentedFrames<=count){check(failure==null){failure.orEmpty()};delay(8)}}
                    }
                    val state=checkNotNull(active.floorState)
                    check(!state.depthWrite && state.depthTest && state.renderables==1)
                    if(expected==null)expected=state else check(expected==state){"Floor changed with pose/camera/lifecycle"}
                    checkNotNull(active.getBitmap(bitmap))
                    // Controlled-fixture body-presence check, calibrated against the inspected
                    // initial run. This is neither segmentation ground truth nor motion accuracy.
                    var foreground=0
                    for(y in 50 until 310)for(x in 170 until 350) {
                        val pixel=bitmap.getPixel(x,y);val r=(pixel shr 16) and 255;val g=(pixel shr 8) and 255;val b=pixel and 255
                        if(r+g+b>190 && maxOf(r,g,b)-minOf(r,g,b)>20)foreground++
                    }
                    if(c.name=="grid-without-body")check(foreground<50){"Unexpected body in empty scene: $foreground"}
                    else check(foreground>1000){"Requested pose is not visibly presented: ${c.name} bodyPixels=$foreground"}
                    val gaps=if(c.name=="actual4500ms")actualGaps else clearance(model.retarget.evaluate(c.pose))
                    evidence.appendLine("${c.name},${state.floorY},${gaps.getOrNull(0)},${gaps.getOrNull(1)},${state.depthWrite},${state.depthTest},${state.renderables},$foreground")
                }
                zip.putNextEntry(ZipEntry("${c.name}.png"));check(bitmap.compress(Bitmap.CompressFormat.PNG,100,zip));zip.closeEntry()
            }
            // Compile and draw the production GLES renderer too. Kotlin compilation cannot
            // catch GLSL uniform errors; fail this device fixture if shader setup or draw fails.
            withFixtureGl(size) { legacy ->
                legacy.pose=actual;legacy.onDrawFrame(null)
                val pixels=ByteBuffer.allocateDirect(size*size*4).order(ByteOrder.nativeOrder())
                GLES20.glReadPixels(0,0,size,size,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels)
                check(GLES20.glGetError()==GLES20.GL_NO_ERROR)
                pixels.rewind();bitmap.copyPixelsFromBuffer(pixels)
                val flipped=Bitmap.createBitmap(bitmap,0,0,size,size,android.graphics.Matrix().apply { preScale(1f,-1f) },false)
                try { zip.putNextEntry(ZipEntry("legacy-actual4500ms.png"));check(flipped.compress(Bitmap.CompressFormat.PNG,100,zip));zip.closeEntry() }
                finally {flipped.recycle()}
            }
            zip.putNextEntry(ZipEntry("evidence.csv"));zip.write(evidence.toString().toByteArray());zip.closeEntry()
        }} finally {bitmap.recycle()}
        return "PASS frames=${cases.size+1} legacyShaderAndDraw=true floorY=${FloorGrid.Y} actualSupport=$actualSupport actualClearance=$actualGaps depthWrite=false depthTest=true rootLiftPreserved=.25 raisedLeft=${one[0]-base[0]} archive=${archive.name}"
    } finally {close();display.release();reader.close()}
}
