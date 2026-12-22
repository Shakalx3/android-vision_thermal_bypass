package dev.kurucan.vision

import com.google.mediapipe.tasks.components.containers.Landmark
import kotlin.math.sqrt

/** Diagnostic-only classifier. It does not feed PinchDetector or application controls. */
class HandGestureRecognizer {
    enum class Gesture(val label: String) {
        NONE("Жест не распознан"),
        OPEN_PALM("Открытая ладонь"),
        FIST("Кулак"),
        POINT("Указательный палец"),
        PEACE("Два пальца"),
        THUMBS_UP("Большой палец вверх"),
    }

    private var candidate = Gesture.NONE
    private var stable = Gesture.NONE
    private var frames = 0

    fun update(points: List<Landmark>): Gesture {
        if (points.size < 21) return reset()

        fun distance(a: Int, b: Int): Float {
            val x = points[a].x() - points[b].x()
            val y = points[a].y() - points[b].y()
            val z = points[a].z() - points[b].z()
            return sqrt(x * x + y * y + z * z)
        }

        // A straight finger forms an angle close to 180 degrees at its PIP joint.
        // This is more reliable than comparing two distances to the wrist.
        fun straight(mcp: Int, pip: Int, tip: Int): Boolean {
            val ax = points[mcp].x() - points[pip].x()
            val ay = points[mcp].y() - points[pip].y()
            val az = points[mcp].z() - points[pip].z()
            val bx = points[tip].x() - points[pip].x()
            val by = points[tip].y() - points[pip].y()
            val bz = points[tip].z() - points[pip].z()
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

        val next = when {
            index && middle && ring && pinky && thumb -> Gesture.OPEN_PALM
            !index && !middle && !ring && !pinky && !thumb -> Gesture.FIST
            index && !middle && !ring && !pinky && !thumb -> Gesture.POINT
            index && middle && !ring && !pinky && !thumb -> Gesture.PEACE
            thumb && !index && !middle && !ring && !pinky -> Gesture.THUMBS_UP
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
