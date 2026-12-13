package com.maxfps.engine

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Choreographer
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.utils.Utils
import kotlin.math.sin

class MainActivity : Activity() {

    companion object {
        init {
            Utils.init()
            System.loadLibrary("maxfps_core")
        }
    }

    private external fun nativeSetThermalHeadroom(headroom: Float)
    private external fun nativeTick(dt: Float, outStats: FloatArray)

    private lateinit var surfaceView: SurfaceView
    private lateinit var hudText: TextView
    private lateinit var choreographer: Choreographer
    private lateinit var uiHelper: UiHelper
    private lateinit var displayHelper: DisplayHelper

    private lateinit var engine: Engine
    private lateinit var renderer: Renderer
    private lateinit var scene: Scene
    private lateinit var view: View
    private lateinit var camera: Camera
    private var cameraEntity: Int = 0
    private var swapChain: SwapChain? = null

    private var activeBackend = "VULKAN"
    private var lastFrameNanos = 0L
    private var lastThermalPollMs = 0L
    private var lastHudUpdateMs = 0L
    private var lastThermalVal = 0.0f
    private var appliedMaxScale = 1.0f

    // Reused every frame: [fps, frameMs, maxScale, tier, elapsedSec]
    private val stats = FloatArray(5)

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            choreographer.postFrameCallback(this)

            val dt = if (lastFrameNanos == 0L) 0.0166f
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat()
            lastFrameNanos = frameTimeNanos

            val nowMs = frameTimeNanos / 1_000_000L

            // Poll Android ADPF Thermal Headroom every 10 seconds
            if (nowMs - lastThermalPollMs >= 10_000L) {
                lastThermalPollMs = nowMs
                pollThermalHeadroom()
            }

            nativeTick(dt, stats)
            val fps = stats[0]
            val frameMs = stats[1]
            val targetMaxScale = stats[2]
            val tier = stats[3].toInt()
            val elapsed = stats[4]

            // Apply C++ thermal ceiling to Filament Dynamic Resolution Scaling
            if (targetMaxScale != appliedMaxScale) {
                appliedMaxScale = targetMaxScale
                applyDynamicResolution(targetMaxScale)
            }

            // Subtle sky pulse to confirm live GPU rendering every frame
            val pulse = 0.04f + 0.02f * sin(elapsed.toDouble()).toFloat()
            renderer.clearOptions = renderer.clearOptions.apply {
                clear = true
                clearColor = floatArrayOf(0.04f, 0.07f + pulse, 0.14f + pulse, 1.0f)
            }

            if (uiHelper.isReadyToRender && swapChain != null) {
                if (renderer.beginFrame(swapChain!!, frameTimeNanos)) {
                    renderer.render(view)
                    renderer.endFrame()
                }
            }

            // Refresh HUD text 4 times/sec (zero overhead)
            if (nowMs - lastHudUpdateMs >= 250L) {
                lastHudUpdateMs = nowMs
                val tierName = when (tier) {
                    2 -> "ULTRA"
                    1 -> "HIGH"
                    else -> "COOL-SAFE"
                }
                val scalePct = (appliedMaxScale * 100).toInt()
                hudText.text = String.format(
                    "GPU: %s  |  FPS: %.1f (%.1f ms)\nTHERMAL: %.2f [%s]  |  DRS MAX: %d%%",
                    activeBackend, fps, frameMs, lastThermalVal, tierName, scalePct
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        root.addView(surfaceView)

        hudText = TextView(this).apply {
            setTextColor(Color.parseColor("#00FF88"))
            setBackgroundColor(Color.parseColor("#99000000"))
            textSize = 14f
            setPadding(24, 16, 24, 16)
            text = "Booting Vulkan + C++ Core..."
        }
        val hudParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply { setMargins(24, 24, 24, 24) }
        root.addView(hudText, hudParams)

        setContentView(root)

        choreographer = Choreographer.getInstance()
        displayHelper = DisplayHelper(this)

        initFilament()
        setupSurfaceHelper()
        pollThermalHeadroom()
    }

    private fun initFilament() {
        engine = try {
            activeBackend = "VULKAN"
            Engine.Builder().backend(Engine.Backend.VULKAN).build()
        } catch (_: Throwable) {
            activeBackend = "OPENGL ES"
            Engine.Builder().backend(Engine.Backend.OPENGL).build()
        }

        renderer = engine.createRenderer()
        scene = engine.createScene()
        view = engine.createView()

        cameraEntity = EntityManager.get().create()
        camera = engine.createCamera(cameraEntity)

        view.scene = scene
        view.camera = camera
        view.antiAliasing = View.AntiAliasing.FXAA
        applyDynamicResolution(1.0f)
    }

    private fun applyDynamicResolution(maxScale: Float) {
        val drs = view.dynamicResolutionOptions
        drs.enabled = true
        drs.minScale = 0.65f
        drs.maxScale = maxScale
        drs.quality = View.QualityLevel.MEDIUM
        view.dynamicResolutionOptions = drs
    }

    private fun setupSurfaceHelper() {
        uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface)
                surfaceView.display?.let { displayHelper.attach(renderer, it) }
            }

            override fun onDetachedFromSurface() {
                displayHelper.detach()
                swapChain?.let {
                    engine.destroySwapChain(it)
                    engine.flushAndWait()
                    swapChain = null
                }
            }

            override fun onResized(width: Int, height: Int) {
                if (height <= 0) return
                val aspect = width.toDouble() / height.toDouble()
                camera.setProjection(70.0, aspect, 0.1, 250.0, Camera.Fov.VERTICAL)
                view.viewport = Viewport(0, 0, width, height)
            }
        }
        uiHelper.attachTo(surfaceView)
    }

    private fun pollThermalHeadroom() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val headroom = pm.getThermalHeadroom(10)
            if (!headroom.isNaN() && headroom >= 0f) {
                lastThermalVal = headroom
                nativeSetThermalHeadroom(headroom)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lastFrameNanos = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    override fun onPause() {
        super.onPause()
        choreographer.removeFrameCallback(frameCallback)
    }

    override fun onDestroy() {
        super.onDestroy()
        choreographer.removeFrameCallback(frameCallback)
        uiHelper.detach()
        engine.destroyRenderer(renderer)
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyCameraComponent(cameraEntity)
        EntityManager.get().destroy(cameraEntity)
        engine.destroy()
    }
}
