package dev.kurucan.vision

import com.google.mediapipe.tasks.components.containers.Landmark
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import kotlin.math.sqrt

/** Diagnostic-only classifier. It does not feed PinchDetector or application controls. */
class HandGestureRecognizer {
    enum class Gesture(val label: String) {
        NONE("Жест не распознан"),
        OPEN_PALM("Открытая ладонь"),
        FIST("Кулак"),
        THUMBS_UP("Большой палец вверх"),
        THUMBS_DOWN("Большой палец вниз"),
    }

    private var candidate = Gesture.NONE
    private var stable = Gesture.NONE
    private var frames = 0

    fun update(world: List<Landmark>, image: List<NormalizedLandmark>, reliable: BooleanArray): Gesture {
        if (world.size < 21 || image.size < 21 || reliable.size < 5 || !reliable.all { it }) return reset()

        fun distance(a: Int, b: Int): Float {
            val x = world[a].x() - world[b].x()
            val y = world[a].y() - world[b].y()
            val z = world[a].z() - world[b].z()
            return sqrt(x * x + y * y + z * z)
        }

        // Keep only the three poses already confirmed to work reliably.
        fun straight(mcp: Int, pip: Int, tip: Int): Boolean {
            val ax = world[mcp].x() - world[pip].x()
            val ay = world[mcp].y() - world[pip].y()
            val az = world[mcp].z() - world[pip].z()
            val bx = world[tip].x() - world[pip].x()
            val by = world[tip].y() - world[pip].y()
            val bz = world[tip].z() - world[pip].z()
            val dot = ax * bx + ay * by + az * bz
            val lengths = sqrt(ax * ax + ay * ay + az * az) *
                sqrt(bx * bx + by * by + bz * bz)
            val cosine = dot / lengths.coerceAtLeast(1e-6f)
            return cosine < -0.55f && distance(tip, 0) > distance(pip, 0) * 1.04f
        }

        val thumb = straight(2, 3, 4)
        val index = straight(5, 6, 8)
        val middle = straight(9, 10, 12)
        val ring = straight(13, 14, 16)
        val pinky = straight(17, 18, 20)

        val fingersCurled = !index && !middle && !ring && !pinky
        val palmScale = kotlin.math.hypot(
            image[9].x() - image[0].x(),
            image[9].y() - image[0].y(),
        ).coerceAtLeast(1e-4f)
        // Image Y grows downward: a thumb tip above its base is thumbs-up.
        val thumbVertical = (image[2].y() - image[4].y()) / palmScale
        // A real thumbs-up/down has the thumb clearly separated from the index MCP.
        // In a fist the thumb may point upward, but usually rests across the curled fingers.
        val thumbSeparation = kotlin.math.hypot(
            image[4].x() - image[5].x(),
            image[4].y() - image[5].y(),
        ) / palmScale
        val thumbAbducted = thumbSeparation > 0.65f

        val next = when {
            index && middle && ring && pinky && thumb -> Gesture.OPEN_PALM
            fingersCurled && (!thumb || !thumbAbducted) -> Gesture.FIST
            thumb && fingersCurled && thumbAbducted && thumbVertical > 0.22f -> Gesture.THUMBS_UP
            thumb && fingersCurled && thumbAbducted && thumbVertical < -0.22f -> Gesture.THUMBS_DOWN
            else -> Gesture.NONE
        }

        if (next == candidate) frames++ else {
            candidate = next
            frames = 1
        }
        if (frames >= 4) stable = candidate
        return stable
    }

    fun reset(): Gesture {
        candidate = Gesture.NONE
        stable = Gesture.NONE
        frames = 0
        return stable
    }
}
