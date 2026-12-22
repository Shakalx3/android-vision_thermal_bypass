package dev.kurucan.vision

import com.google.mediapipe.tasks.components.containers.Landmark
import kotlin.math.sqrt

/**
 * Diagnostic-only static gesture classifier. It consumes world landmarks and never
 * feeds commands into PinchDetector or the application control pipeline.
 */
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
        // Compare fingertip-to-wrist reach with the corresponding PIP-to-wrist reach.
        // Ratios are scale-independent and work in MediaPipe's 3D world coordinates.
        fun extended(tip: Int, pip: Int): Boolean =
            distance(tip, 0) > distance(pip, 0) * 1.12f
        val thumb = distance(4, 5) > distance(3, 5) * 1.12f
        val index = extended(8, 6)
        val middle = extended(12, 10)
        val ring = extended(16, 14)
        val pinky = extended(20, 18)
        val next = when {
            thumb && index && middle && ring && pinky -> Gesture.OPEN_PALM
            !thumb && !index && !middle && !ring && !pinky -> Gesture.FIST
            !thumb && index && !middle && !ring && !pinky -> Gesture.POINT
            !thumb && index && middle && !ring && !pinky -> Gesture.PEACE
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
