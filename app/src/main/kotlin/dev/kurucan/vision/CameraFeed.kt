package dev.kurucan.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Rear camera: real-world passthrough and/or hand tracking. Frames are processed in memory only;
 * they are never stored, and the app has no internet permission.
 */
class CameraFeed(
    private val activity: ComponentActivity,
    private val pinch: PinchDetector,
    private val onFrame: () -> Unit,
    private val onError: (String) -> Unit,
) {
    /** While room scanning owns the camera, frames come from outside. */
    private val busy = AtomicBoolean()
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var passthrough = false
    private var hands = false
    private var analysis: ImageAnalysis? = null

    val lock = Any()
    /** Read under [lock]. */
    var frame: Bitmap? = null
        private set

    // Worker thread only.
    private var landmarker: HandLandmarker? = null
    private var small: Bitmap? = null
    private var lastDetect = 0L
    @Volatile private var lastHand = 0L
    /** Latest detected landmarks, redrawn onto every camera frame to avoid flicker. */
    @Volatile private var skeletonPoints: FloatArray? = null
    // Worker-thread-only low-pass state for the visual skeleton (does not affect gesture input).
    private var filteredSkeleton: FloatArray? = null
    private var previousFingerPoints: FloatArray? = null
    private val fingerReliableFrames = IntArray(5)
    @Volatile private var visibleFingers = BooleanArray(5)
    private val gestureRecognizer = HandGestureRecognizer()
    @Volatile private var gestureLabel = HandGestureRecognizer.Gesture.NONE.label
    private var external: Bitmap? = null
    private var handsFailed = false
    private var statFrames = 0
    private var statHands = 0
    private var statSince = 0L
    private var landmarkLogSince = 0L
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun configure(passthrough: Boolean, hands: Boolean) {
        if (passthrough == this.passthrough && hands == this.hands) return
        this.passthrough = passthrough
        this.hands = hands
        if (!passthrough && !hands) {
            provider?.unbindAll()
            worker.execute { pinch.reset() }
            return
        }
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                provider = future.get()
                bind()
            } catch (e: Exception) {
                Log.e("Vision", "camera", e)
                onError("Couldn't open the camera")
            }
        }, activity.mainExecutor)
    }

    /** Keep the image upright if the display rotates to landscape later. */
    fun onRotation(rotation: Int) {
        analysis?.targetRotation = rotation
    }

    fun close() {
        provider?.unbindAll()
        worker.execute {
            landmarker?.close()
            landmarker = null
        }
        worker.shutdown()
    }

    private fun bind() {
        val p = provider ?: return
        val passthrough = passthrough
        val hands = hands
        p.unbindAll()
        if (!passthrough && !hands) return
        val size = if (passthrough) Size(1280, 960) else Size(640, 480)
        val analysis = ImageAnalysis.Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    ).build(),
            )
            .setTargetRotation(activity.display.rotation)
            .build()
        this.analysis = analysis
        analysis.setAnalyzer(worker) { image ->
            image.use {
                store(it)
                if (passthrough) onFrame()
                if (hands && due()) frame?.let { f ->
                    detect(f) { x, y, out, i ->
                        out[i] = (x * 2 - 1) * Environment.CAM_TAN_X
                        out[i + 1] = (1 - y * 2) * Environment.CAM_TAN_Y
                    }
                }
            }
        }
        p.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
    }

    private fun store(image: ImageProxy) {
        val source = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val sideways = rotation % 180 != 0
        val w = if (sideways) source.height else source.width
        val h = if (sideways) source.width else source.height
        synchronized(lock) {
            val target = frame?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { frame = it }
            val m = Matrix().apply {
                postTranslate(-source.width / 2f, -source.height / 2f)
                postRotate(rotation.toFloat())
                postTranslate(w / 2f, h / 2f)
            }
            Canvas(target).drawBitmap(source, m, null)
            skeletonPoints?.let { drawHandSkeleton(target, it, gestureLabel) }
        }
        source.recycle()
    }

    /** Check often while a hand is visible and rarely once it has been gone a while: no wasted heat with the hand down. */
    private fun due(): Boolean {
        val now = SystemClock.uptimeMillis()
        val idle = now - lastHand
        return now - lastDetect >= if (idle < 1500) 30 else if (idle < 4000) 60 else 140
    }

    private var handPixels: java.nio.ByteBuffer? = null

    /** Whether a new hand image should be requested (rate limit and idle worker). */
    fun wantsHands(): Boolean = due() && !busy.get()

    /** GL thread: buffer to fill if hands should be detected, otherwise null. */
    fun handBuffer(w: Int, h: Int): java.nio.ByteBuffer? {
        if (!due() || !busy.compareAndSet(false, true)) return null
        return handPixels?.takeIf { it.capacity() == w * h * 4 }
            ?: java.nio.ByteBuffer.allocateDirect(w * h * 4).also { handPixels = it }
    }

    /** [lens]: fx, fy, cx, cy relative to the texture (0..1). [flip]: the image was read rotated 180 degrees. */
    fun submitBuffer(w: Int, h: Int, lens: FloatArray, flip: Boolean, filled: Boolean) {
        if (!filled) return busy.set(false)
        val l = lens.copyOf()
        val ok = runCatching {
            worker.execute {
                try {
                    val bitmap = external?.takeIf { it.width == w && it.height == h }
                        ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { external = it }
                    handPixels!!.rewind()
                    bitmap.copyPixelsFromBuffer(handPixels!!)
                    detect(bitmap) { x, y, out, i ->
                        val u = if (flip) 1 - x else x
                        val v = if (flip) 1 - y else y
                        val s = if (flip) -1f else 1f
                        out[i] = s * (u - l[2]) / l[0]
                        out[i + 1] = s * (l[3] - v) / l[1]
                    }
                } catch (e: Exception) {
                    Log.w("Vision", "hand image", e)
                } finally {
                    busy.set(false)
                }
            }
        }.isSuccess
        if (!ok) busy.set(false)
    }

    fun handsStopped() {
        runCatching { worker.execute { pinch.reset() } }
    }

    private fun detect(source: Bitmap, project: (Float, Float, FloatArray, Int) -> Unit) {
        val now = SystemClock.uptimeMillis()
        lastDetect = now
        if (handsFailed) return
        // An already small image is passed as is, keeping its aspect ratio.
        val target = if (source.width <= DETECT_W) source else
            (small ?: Bitmap.createBitmap(DETECT_W, DETECT_H, Bitmap.Config.ARGB_8888).also { small = it }).also {
                Canvas(it).drawBitmap(source, null, Rect(0, 0, DETECT_W, DETECT_H), paint)
            }
        try {
            val detector = landmarker ?: create().also { landmarker = it }
            handle(detector.detectForVideo(BitmapImageBuilder(target).build(), now), project)
        } catch (e: Exception) {
            Log.e("Vision", "hand tracking", e)
            handsFailed = true
            onError("Couldn't start hand tracking")
        }
    }

    private var lastPalm = 0f

    private fun handle(result: HandLandmarkerResult, project: (Float, Float, FloatArray, Int) -> Unit) {
        statFrames++
        val hand = result.landmarks().firstOrNull()
        val world = result.worldLandmarks().firstOrNull()
        if (hand == null || world == null) {
            skeletonPoints = null
            filteredSkeleton = null
            previousFingerPoints = null
            fingerReliableFrames.fill(0)
            visibleFingers = BooleanArray(5)
            gestureLabel = gestureRecognizer.reset().label
            stats(null)
            return pinch.lost()
        }
        statHands++
        fun distance(a: Int, b: Int) = sqrt(
            (world[a].x() - world[b].x()).let { it * it } + (world[a].y() - world[b].y()).let { it * it } +
                (world[a].z() - world[b].z()).let { it * it },
        )
        val gap = distance(4, 8) / distance(0, 9).coerceAtLeast(0.01f)
        lastHand = SystemClock.uptimeMillis()
        val reliable = assessFingerReliability(hand)
        visibleFingers = reliable
        gestureLabel = gestureRecognizer.update(world, hand, reliable).label
        val tips = FloatArray(10)
        for ((i, joint) in TIPS.withIndex()) project(hand[joint].x(), hand[joint].y(), tips, i * 2)
        // Distance = real size / angular size; several palm edges together so it stays stable as the hand turns.
        var real = 0f
        var seen = 0f
        val a = FloatArray(2)
        val b = FloatArray(2)
        for ((p, q) in PALM) {
            real += hypot(world[p].x() - world[q].x(), world[p].y() - world[q].y())
            project(hand[p].x(), hand[p].y(), a, 0)
            project(hand[q].x(), hand[q].y(), b, 0)
            seen += hypot(a[0] - b[0], a[1] - b[1])
        }
        // Palm facing: winding of wrist, index and pinky knuckles (clockwise) + which hand it is.
        // MediaPipe assumes a mirrored image; with the rear camera the right hand is reported as "Left".
        val w0 = FloatArray(2); project(hand[0].x(), hand[0].y(), w0, 0)
        project(hand[5].x(), hand[5].y(), a, 0)
        project(hand[17].x(), hand[17].y(), b, 0)
        val ax = a[0] - w0[0]; val ay = a[1] - w0[1]; val bx = b[0] - w0[0]; val by = b[1] - w0[1]
        val turn = (ax * by - ay * bx) / (hypot(ax, ay) * hypot(bx, by)).coerceAtLeast(1e-5f)
        val label = result.handedness().firstOrNull()?.firstOrNull()?.categoryName()
        val palm = when (label) { "Left" -> turn; "Right" -> -turn; else -> 0f }
        lastPalm = palm
        stats(gap)
        val raw = FloatArray(42).also { points ->
            for (i in 0 until 21) {
                points[i * 2] = hand[i].x()
                points[i * 2 + 1] = hand[i].y()
            }
        }
        // Adaptive EMA: suppress small landmark noise, but follow deliberate fast movement.
        val previous = filteredSkeleton
        val filtered = FloatArray(42)
        for (i in raw.indices) {
            val old = previous?.get(i) ?: raw[i]
            val delta = kotlin.math.abs(raw[i] - old)
            val alpha = if (delta > 0.025f) 0.65f else 0.25f
            filtered[i] = old + alpha * (raw[i] - old)
        }
        filteredSkeleton = filtered
        skeletonPoints = filtered
        logLandmarks(hand, world)
        // Unreliable landmarks are skipped, not treated as a lost hand. Calling lost()
        // here can trigger onHandLost() after a few frames and disrupt the VR session.
        if (reliable[0] && reliable[1]) pinch.update(tips, gap, real / seen.coerceAtLeast(0.01f), palm)
    }


    /** Reject malformed, collapsed, out-of-frame, or abruptly jumping finger chains. */
    private fun assessFingerReliability(hand: List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark>): BooleanArray {
        val points = FloatArray(42)
        for (i in 0 until 21) { points[i * 2] = hand[i].x(); points[i * 2 + 1] = hand[i].y() }
        val palmScale = hypot(points[18] - points[0], points[19] - points[1]).coerceAtLeast(0.04f)
        val previous = previousFingerPoints
        val branches = arrayOf(intArrayOf(1,2,3,4), intArrayOf(5,6,7,8), intArrayOf(9,10,11,12),
            intArrayOf(13,14,15,16), intArrayOf(17,18,19,20))
        val reliable = BooleanArray(5)
        for (f in 0..4) {
            val joints = branches[f]
            var valid = joints.all { j -> val x=points[j*2]; val y=points[j*2+1]
                x.isFinite() && y.isFinite() && x in 0f..1f && y in 0f..1f }
            var total = 0f
            for (k in 1 until joints.size) {
                val a=joints[k-1]; val b=joints[k]
                val length=hypot(points[b*2]-points[a*2], points[b*2+1]-points[a*2+1])
                total += length
                if (length < palmScale*0.025f || length > palmScale*0.85f) valid=false
            }
            val a=joints.first(); val b=joints.last()
            val span=hypot(points[b*2]-points[a*2], points[b*2+1]-points[a*2+1])
            if (span < palmScale*0.075f || total > palmScale*2.8f) valid=false
            if (previous != null) {
                var jump=0f
                for (j in joints) jump=maxOf(jump,hypot(points[j*2]-previous[j*2],points[j*2+1]-previous[j*2+1]))
                if (jump > palmScale*0.42f) valid=false
            }
            fingerReliableFrames[f] = if (valid) (fingerReliableFrames[f]+1).coerceAtMost(3) else 0
            reliable[f] = fingerReliableFrames[f] >= 2
        }
        previousFingerPoints=points
        return reliable
    }

    /** Draw only branches that pass the same per-finger reliability gate as recognition. */
    private fun drawHandSkeleton(bitmap: Bitmap, points: FloatArray, gesture: String) {
        val visible = visibleFingers
        val canvas = Canvas(bitmap)
        val scale = minOf(bitmap.width, bitmap.height).toFloat()
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style=Paint.Style.STROKE; strokeWidth=(scale*0.008f).coerceAtLeast(2f)
            strokeCap=Paint.Cap.ROUND; strokeJoin=Paint.Join.ROUND
        }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL }
        val colors=intArrayOf(Color.WHITE,Color.YELLOW,Color.CYAN,Color.GREEN,Color.MAGENTA)
        for ((a,b,finger) in HAND_CONNECTIONS) {
            if ((finger in 1..4 && !visible[finger-1]) || (finger == 0 && a >= 17 && b >= 17 && !visible[4])) continue
            line.color=colors[finger]
            canvas.drawLine(points[a*2]*bitmap.width,points[a*2+1]*bitmap.height,
                points[b*2]*bitmap.width,points[b*2+1]*bitmap.height,line)
        }
        val radius=(scale*0.012f).coerceAtLeast(3f)
        val textPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=Color.WHITE; textSize=(scale*0.045f).coerceAtLeast(18f)
            typeface=android.graphics.Typeface.create("sans-serif-medium",android.graphics.Typeface.BOLD)
            setShadowLayer(4f,1f,1f,Color.BLACK)
        }
        canvas.drawText(gesture,scale*0.035f,scale*0.075f,textPaint)
        for (i in 0 until 21) {
            val finger=when(i) { in 1..4->1; in 5..8->2; in 9..12->3; in 13..16->4; in 17..20->5; else->0 }
            if (finger in 1..5 && !visible[finger-1]) continue
            dot.color=colors[finger]
            canvas.drawCircle(points[i*2]*bitmap.width,points[i*2+1]*bitmap.height,radius,dot)
        }
    }

    /** Diagnostic build: log all 21 normalized image and world landmarks once per second. */
    private fun logLandmarks(hand: List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark>, world: List<com.google.mediapipe.tasks.components.containers.Landmark>) {
        val now = SystemClock.uptimeMillis()
        if (now - landmarkLogSince < 1000) return
        landmarkLogSince = now
        val imagePoints = hand.mapIndexed { i, p -> String.format(java.util.Locale.US, "%d:%.2f,%.2f,%.2f", i, p.x(), p.y(), p.z()) }.joinToString(" ")
        val worldPoints = world.mapIndexed { i, p -> String.format(java.util.Locale.US, "%d:%.3f,%.3f,%.3f", i, p.x(), p.y(), p.z()) }.joinToString(" ")
        Log.i("VisionHands", "image[$imagePoints]")
        Log.i("VisionHands", "world[$worldPoints]")
    }

    /** Only numbers are logged, for tuning; images are never stored. */
    private fun stats(gap: Float?) {
        val now = SystemClock.uptimeMillis()
        if (now - statSince < 1000) return
        Log.i("Vision", "hand: frames=$statFrames seen=$statHands gap=${gap?.let { "%.2f".format(it) } ?: "-"} palm=${"%.2f".format(lastPalm)}")
        statSince = now
        statFrames = 0
        statHands = 0
    }

    private fun create(): HandLandmarker {
        fun build(delegate: Delegate) = HandLandmarker.createFromOptions(
            activity.applicationContext,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(delegate).build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.4f)
                // Confidence drops when fingers touch; don't drop the hand right away.
                .setMinHandPresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .build(),
        )
        return try {
            build(Delegate.GPU)
        } catch (e: Exception) {
            Log.w("Vision", "no GPU, falling back to CPU", e)
            build(Delegate.CPU)
        }
    }

    private companion object {
        const val DETECT_W = 640
        const val DETECT_H = 480
        val TIPS = intArrayOf(4, 8, 12, 16, 20)
        val PALM = listOf(0 to 5, 0 to 17, 5 to 17, 0 to 9)
        val HAND_CONNECTIONS = listOf(
            Triple(0, 1, 1), Triple(1, 2, 1), Triple(2, 3, 1), Triple(3, 4, 1),
            Triple(0, 5, 2), Triple(5, 6, 2), Triple(6, 7, 2), Triple(7, 8, 2),
            Triple(0, 9, 3), Triple(9, 10, 3), Triple(10, 11, 3), Triple(11, 12, 3),
            Triple(0, 13, 4), Triple(13, 14, 4), Triple(14, 15, 4), Triple(15, 16, 4),
            Triple(0, 17, 0), Triple(17, 18, 0), Triple(18, 19, 0), Triple(19, 20, 0),
            Triple(5, 9, 2), Triple(9, 13, 3), Triple(13, 17, 4),
        )
    }
}
