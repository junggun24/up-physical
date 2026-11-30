package com.upphysical.app.motionviewer

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Build
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import com.google.android.filament.*
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.*
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.Vec3
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.*

/** Texture updates are a proxy for distinct submitted motion reaching this TextureView. */
internal data class HighRefreshStats(
    val preparedSamples: Long,
    val frameCallbacks: Long,
    val submittedSamples: Long,
    val submittedInterpolatedSamples: Long,
    val presentedSamples: Long,
    val presentedInterpolatedSamples: Long,
    val bufferMisses: Long,
)

/** Receives the exact displayed pose and orbit of the neighbouring legacy viewport on the UI thread. */
internal class AthleteSurfaceView(context: Context, private val outfit: AthleteOutfit = AthleteOutfit.Original,
    private val onError: (String) -> Unit) :
    TextureView(context), Choreographer.FrameCallback {
    private var gpu: AthleteScene? = null
    private var helper: UiHelper? = null
    private var pose = AvatarPose()
    private var stableRig: AthleteRetarget.Result? = null
    private var landing: LandingCorrection? = null
    private var racket: AthleteRacketDirection? = null
    val racketVisible: Boolean get() = gpu?.racketVisible == true
    internal val floorState: FloorGridState? get() = gpu?.floorState
    private var yaw = 0f
    private var pitch = 8f
    private var distance = 3.2f
    private var resumed = true
    private var scheduled = false
    private var dirty = true
    private var closed = false
    private var failed = false
    private var playbackFrame: (() -> Unit)? = null
    private var motionVersion = 0L
    private var motionInterpolated = false
    private var submittedVersion = 0L
    private var submittedInterpolated = false
    private var textureVersion = 0L
    private val preparedSamples = AtomicLong()
    private var frameCallbacks = 0L
    private var submittedSamples = 0L
    private var submittedInterpolatedSamples = 0L
    private var presentedSamples = 0L
    private var presentedInterpolatedSamples = 0L
    private var bufferMisses = 0L
    var presentedFrames: Long = 0
        private set
    init { contentDescription = "운동선수 캐릭터" }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (closed || failed) return
        try {
            Filament.init()
            Gltfio.init()
            val scene = AthleteScene(Engine.create(), context)
            gpu = scene
            display?.let(scene::attachDisplay)
            fun assetBuffer(name: String): ByteBuffer {
                val raw = context.assets.open(name).use { it.readBytes() }
                val bytes = if (name == "athlete.glb") recolourAthlete(raw, outfit) else raw
                return ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); flip() }
            }
            scene.load(assetBuffer("athlete.glb"), assetBuffer("racket.glb"))
            val ui = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
            helper = ui
            ui.renderCallback = object : UiHelper.RendererCallback {
                override fun onNativeWindowChanged(surface: Surface) { scene.swap(surface); redraw() }
                override fun onDetachedFromSurface() { scene.swap(null) }
                override fun onResized(w: Int, h: Int) { scene.resize(w, h); redraw() }
            }
            ui.attachTo(this)
            val callbacks = checkNotNull(surfaceTextureListener)
            surfaceTextureListener = object : SurfaceTextureListener by callbacks {
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                    callbacks.onSurfaceTextureUpdated(surface)
                    presentedFrames++
                    if (textureVersion != submittedVersion) {
                        textureVersion = submittedVersion
                        presentedSamples++
                        if (submittedInterpolated) presentedInterpolatedSamples++
                    }
                }
            }
            updateRefreshRate()
            redraw()
        } catch (ex: RuntimeException) { report(ex) }
        catch (ex: java.io.IOException) { report(ex) }
        catch (ex: LinkageError) { report(ex) }
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }
    fun showPose(pose: AvatarPose, landing: LandingCorrection? = null, racket: AthleteRacketDirection? = null) {
        this.pose = pose
        this.stableRig = null
        this.landing = landing
        this.racket = racket
        redraw()
    }
    /** Precomputed on IO from the same source-time base as the landing planner. */
    fun showRigPose(pose:AvatarPose,result:AthleteRetarget.Result,landing:LandingCorrection?=null,racket:AthleteRacketDirection?=null) {
        this.pose=pose;this.stableRig=result;this.landing=landing;this.racket=racket;redraw()
    }
    internal fun showPlaybackPose(frame: AvatarPresentation) {
        // Called from the view's current Choreographer callback. No second redraw callback.
        pose = frame.key.display.avatar
        stableRig = frame.rig
        landing = null
        racket = frame.racket
        motionInterpolated = frame.interpolated
        motionVersion++
    }
    internal fun notePreparedSample() { preparedSamples.incrementAndGet() }
    internal fun noteBufferMiss() { bufferMisses++ }
    internal fun highRefreshStats(): HighRefreshStats = HighRefreshStats(
        preparedSamples.get(), frameCallbacks, submittedSamples, submittedInterpolatedSamples,
        presentedSamples, presentedInterpolatedSamples, bufferMisses,
    )
    internal fun setPlaybackFrame(handler: (() -> Unit)?) {
        playbackFrame = handler
        updateRefreshRate()
        if (handler != null) scheduleFrame()
    }
    internal fun clearPlaybackFrame(handler: () -> Unit) {
        if (playbackFrame === handler) setPlaybackFrame(null)
    }
    private fun updateRefreshRate() {
        if (Build.VERSION.SDK_INT < 35) return
        val target = if (playbackFrame != null && resumed && !closed) display?.let { screen ->
            val current = screen.mode
            screen.supportedModes.filter {
                it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
            }.maxOfOrNull { it.refreshRate }
        } else null
        setRequestedFrameRate(target ?: REQUESTED_FRAME_RATE_CATEGORY_DEFAULT)
    }
    fun showCamera(yaw: Float, pitch: Float, distance: Float) {
        this.yaw = yaw; this.pitch = pitch; this.distance = distance
        redraw()
    }
    fun onResume() { resumed = true; updateRefreshRate(); redraw() }
    fun onPause() { resumed = false; updateRefreshRate(); cancelFrame() }
    fun close() { closed = true; release() }

    private fun redraw() {
        dirty = true
        scheduleFrame()
    }
    private fun scheduleFrame() {
        if (scheduled || !resumed || closed || failed || gpu == null || !isAttachedToWindow) return
        scheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }
    override fun doFrame(timeNanos: Long) {
        scheduled = false
        if (!resumed || helper?.isReadyToRender != true) return
        try {
            playbackFrame?.let { step -> frameCallbacks++; step() }
            if (dirty || submittedVersion != motionVersion) {
                val drawn = gpu?.render(timeNanos, pose, landing, racket, yaw, pitch, distance, stableRig)
                dirty = drawn == false
                if (drawn == true && submittedVersion != motionVersion) {
                    submittedVersion = motionVersion
                    submittedInterpolated = motionInterpolated
                    submittedSamples++
                    if (submittedInterpolated) submittedInterpolatedSamples++
                }
            }
            if (dirty || playbackFrame != null) scheduleFrame()
        } catch (ex: RuntimeException) { report(ex) }
    }
    private fun cancelFrame() {
        if (scheduled) Choreographer.getInstance().removeFrameCallback(this)
        scheduled = false
    }
    private fun release() {
        setPlaybackFrame(null)
        cancelFrame()
        helper?.detach()
        helper = null
        gpu?.close()
        gpu = null
    }
    private fun report(ex: Throwable) {
        Log.w("AthleteSurface", "Unable to render athlete", ex)
        failed = true
        release()
        post { if (!closed) onError("운동선수 캐릭터를 표시할 수 없어요.") }
    }
}

private class AthleteScene(private val engine: Engine, context: Context) {
    private val renderer = engine.createRenderer()
    private val displayHelper = DisplayHelper(context)
    private val scene = engine.createScene()
    private val view = engine.createView()
    private val entities = EntityManager.get()
    private val cameraEntity = entities.create()
    private val camera = engine.createCamera(cameraEntity)
    private val materials = UbershaderProvider(engine)
    private val loader = AssetLoader(engine, materials, entities)
    private val resources = ResourceLoader(engine)
    private val lights = mutableListOf<Int>()
    private var ambient: IndirectLight? = null
    private var chain: SwapChain? = null
    private var asset: FilamentAsset? = null
    private var renderables = intArrayOf()
    private var morphInstances = intArrayOf()
    private lateinit var rig: AthleteRetarget
    private lateinit var joints: Map<String, Int>
    private var gridAsset: FilamentAsset? = null
    private var racketAsset: FilamentAsset? = null
    private var racketRoot = 0
    private var racketEntities = intArrayOf()
    var racketVisible = false
        private set
    private var lastLanding: LandingCorrection? = null
    private var lastRacket: AthleteRacketDirection? = null
    private var visible = false
    private var lastPose: AvatarPose? = null
    private var lastStable: AthleteRetarget.Result? = null

    fun attachDisplay(display: android.view.Display) { displayHelper.attach(renderer, display) }

    fun load(buffer: ByteBuffer, racketBuffer: ByteBuffer) {
        val body = requireNotNull(loader.createAsset(buffer)) { "Invalid athlete.glb" }
        asset = body
        resources.loadResources(body)
        val tm = engine.transformManager
        joints = AthleteRetarget.names.associateWith { name ->
            val id = body.getFirstEntityByName(name)
            require(id != 0) { "Missing rig joint $name" }
            tm.getInstance(id)
        }
        rig = AthleteRetarget(joints.mapValues { (_, instance) ->
            val m = tm.getTransform(instance, FloatArray(16))
            Vec3(m[12].toDouble(), m[13].toDouble(), m[14].toDouble())
        })
        renderables = body.renderableEntities
        val rm = engine.renderableManager
        val correctives = listOf("LeftShoulderLift","RightShoulderLift","LeftElbowBend","RightElbowBend")
        morphInstances = renderables.map { entity ->
            val instance = rm.getInstance(entity)
            rm.setCulling(instance, false) // The bind-pose AABB does not enclose an overhead serve.
            val count = rm.getMorphTargetCount(instance)
            if (count > 0) {
                require(count == 4 && body.getMorphTargetNames(entity).toList() == correctives) { "Unexpected athlete corrective layout" }
                instance
            } else null
        }.filterNotNull().toIntArray()
        body.releaseSourceData()
        val equipment = requireNotNull(loader.createAsset(racketBuffer)) { "Invalid racket.glb" }
        racketAsset = equipment
        resources.loadResources(equipment)
        racketRoot = tm.getInstance(equipment.root)
        racketEntities = equipment.renderableEntities
        equipment.releaseSourceData()
        val grid = requireNotNull(loader.createAsset(FloorGrid.glb())) { "Invalid virtual grid" }
        gridAsset = grid
        resources.loadResources(grid)
        for(entity in grid.renderableEntities) {
            val instance=rm.getInstance(entity)
            val material=rm.getMaterialInstanceAt(instance,0)
            material.setDepthWrite(FloorGrid.DEPTH_WRITE)
            material.setDepthCulling(FloorGrid.DEPTH_TEST)
            rm.setCastShadows(instance,false)
            rm.setReceiveShadows(instance,false)
        }
        scene.addEntities(grid.renderableEntities)
        grid.releaseSourceData()
        view.scene = scene
        view.camera = camera
        camera.setExposure(16f, 1f / 125, 100f)
        renderer.clearOptions = Renderer.ClearOptions().apply {
            clear = true
            clearColor = floatArrayOf(.0086f, .0222f, .0331f, 1f)
        }
        ambient = IndirectLight.Builder().irradiance(1, floatArrayOf(1f, 1f, 1f)).intensity(22_000f).build(engine)
        scene.indirectLight = ambient
        fun directional(x: Float, y: Float, z: Float, intensity: Float) {
            val entity = entities.create()
            lights += entity
            LightManager.Builder(LightManager.Type.DIRECTIONAL).direction(x,y,z).intensity(intensity)
                .castShadows(false).build(engine, entity)
            scene.addEntity(entity)
        }
        directional(.48f,-.75f,-.6f, 82_000f)
        directional(-.8f,-.15f,.6f, 35_000f)
    }
    val floorState: FloorGridState? get() {
        val grid=gridAsset ?: return null
        val rm=engine.renderableManager
        val material=rm.getMaterialInstanceAt(rm.getInstance(grid.renderableEntities.first()),0)
        val tm=engine.transformManager
        val matrix=tm.getTransform(tm.getInstance(grid.root),FloatArray(16)).toList()
        return FloorGridState(FloorGrid.Y,matrix,material.isDepthWriteEnabled,material.isDepthCullingEnabled,grid.renderableEntities.size)
    }
    fun swap(surface: Surface?) {
        chain?.let { engine.destroySwapChain(it); engine.flushAndWait() }
        chain = surface?.let(engine::createSwapChain)
    }
    fun resize(w: Int, h: Int) {
        if (w < 1 || h < 1) return
        view.viewport = Viewport(0, 0, w, h)
        val aspect = w.toDouble() / h
        val fov = Math.toDegrees(2 * atan(tan(Math.toRadians(21.0)) / minOf(1.0, aspect / .86)))
        camera.setProjection(fov, aspect, .05, 30.0, Camera.Fov.VERTICAL)
    }
    fun render(time: Long, pose: AvatarPose, landing: LandingCorrection?, racket: AthleteRacketDirection?, yaw: Float, pitch: Float, distance: Float, stable:AthleteRetarget.Result? = null): Boolean {
        val swap = chain ?: return true
        if (pose !== lastPose || landing !== lastLanding || racket != lastRacket || stable !== lastStable) {
            val base = stable ?: rig.evaluate(pose)
            val result = landing?.apply(base) ?: base
            val supported = result.transforms.isNotEmpty()
            if (supported != visible) {
                if (supported) scene.addEntities(renderables) else scene.removeEntities(renderables)
                visible = supported
            }
            if (supported) {
                val tm = engine.transformManager
                tm.openLocalTransformTransaction()
                try { for ((name, matrix) in result.transforms) tm.setTransform(joints.getValue(name), matrix) }
                finally { tm.commitLocalTransformTransaction() }
                for (instance in morphInstances) engine.renderableManager.setMorphWeights(instance, result.correctives, 0)
                asset!!.instance.animator.updateBoneMatrices()
            }
            val matrix = racket?.transform(result.transforms)
            if (matrix != null) engine.transformManager.setTransform(racketRoot, matrix)
            if ((matrix != null) != racketVisible) {
                if (matrix != null) scene.addEntities(racketEntities) else scene.removeEntities(racketEntities)
                racketVisible = matrix != null
            }
            lastRacket = racket
            lastLanding = landing
            lastPose = pose
            lastStable = stable
        }
        val a = Math.toRadians(yaw.toDouble())
        val b = Math.toRadians(pitch.toDouble())
        camera.lookAt(distance*sin(a)*cos(b), AVATAR_FOCUS_Y+distance*sin(b), distance*cos(a)*cos(b), 0.0,AVATAR_FOCUS_Y.toDouble(),0.0, 0.0,1.0,0.0)
        if (!renderer.beginFrame(swap,time)) return false
        renderer.render(view)
        renderer.endFrame()
        return true
    }
    fun close() {
        displayHelper.detach()
        swap(null)
        if (visible) scene.removeEntities(renderables)
        if (racketVisible) scene.removeEntities(racketEntities)
        gridAsset?.let { scene.removeEntities(it.renderableEntities); loader.destroyAsset(it) }
        gridAsset = null
        racketAsset?.let(loader::destroyAsset)
        asset?.let(loader::destroyAsset)
        resources.destroy()
        loader.destroy()
        materials.destroyMaterials()
        materials.destroy()
        engine.destroyView(view)
        engine.destroyRenderer(renderer)
        engine.destroyScene(scene)
        ambient?.let(engine::destroyIndirectLight)
        for (id in lights) { engine.destroyEntity(id); entities.destroy(id) }
        engine.destroyCameraComponent(cameraEntity)
        entities.destroy(cameraEntity)
        engine.destroy()
    }
}
