package com.upphysical.app.motionviewer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Local Y runs from the proximal joint (-.5) to the distal joint (+.5).
 * Each cross-section has a width, depth and forward offset in its local frame. */
internal enum class Form { SHIRT, ARM, FOREARM, THIGH, CALF, HAND, THUMB, SHOE, NECK, HEAD, NEUTRAL_HEAD, ROUND, STAGE, RACKET }

internal object MannequinMesh {
    private data class Ring(val y: Double, val width: Double, val depth: Double = width, val front: Double = 0.0)
    private data class Point(val x: Double, val y: Double, val z: Double)
    private const val SKIN = 0xDAA98B
    private const val JERSEY = 0x338B91
    private const val PANEL = 0x226A74
    private const val TRIM = 0x89C8BC
    private const val SHORTS = 0x374D62
    private const val SOCK = 0xD7DEDA
    private const val RUBBER = 0x869A97
    private const val SLICES = 32

    private fun rings(form: Form) = when (form) {
        // Shoulder and hip rings are skinned to their own measured lateral axes in the shader.
        Form.SHIRT -> listOf(Ring(-.74, .20, .40), Ring(-.68, .77, .85, -.08), Ring(-.55, 1.09, 1.08, -.06),
            Ring(-.40, 1.09, 1.04), Ring(-.32, 1.02, .98), Ring(-.28, 1.01, .96),
            Ring(-.13, .94, .90), Ring(.02, .95, .97, .04), Ring(.19, 1.0, 1.04, .06),
            Ring(.33, 1.03, 1.03, .07), Ring(.41, 1.03, .87, .02), Ring(.48, .84, .64),
            Ring(.53, .40, .49), Ring(.54, .30, .42), Ring(.55, .01))
        Form.ARM -> listOf(Ring(-.62, .08), Ring(-.56, .62), Ring(-.46, .98), Ring(-.28, 1.05), Ring(-.13, .97),
            Ring(-.10, .94), Ring(-.08, .84), Ring(.09, .88), Ring(.26, .78), Ring(.44, .62), Ring(.54, .43), Ring(.59, .05))
        Form.FOREARM -> listOf(Ring(-.61, .06), Ring(-.53, .66), Ring(-.44, .90), Ring(-.27, 1.03),
            Ring(-.05, .98), Ring(.17, .77), Ring(.42, .56), Ring(.53, .50), Ring(.57, .06))
        Form.THIGH -> listOf(Ring(-.69, .08), Ring(-.59, .69), Ring(-.48, .93), Ring(-.34, 1.03),
            Ring(-.14, .97), Ring(-.035, .92), Ring(-.015, .91), Ring(.005, .82),
            Ring(.15, .78), Ring(.34, .65), Ring(.48, .55), Ring(.56, .40), Ring(.60, .05))
        Form.CALF -> listOf(Ring(-.62, .06), Ring(-.54, .70), Ring(-.44, .84), Ring(-.28, 1.02), Ring(-.12, 1.08),
            Ring(.05, .93), Ring(.23, .65), Ring(.30, .59), Ring(.32, .60), Ring(.47, .53), Ring(.57, .46), Ring(.60, .04))
        Form.HAND -> listOf(Ring(-.60, .08), Ring(-.52, .58), Ring(-.35, .77), Ring(-.08, 1.06, 1.06),
            Ring(.17, 1.09, .85), Ring(.39, .97, .68), Ring(.52, .76, .57), Ring(.62, .19, .20), Ring(.63, .04))
        Form.THUMB -> listOf(Ring(-.58, .05), Ring(-.48, .83), Ring(-.18, 1.02), Ring(.20, .79), Ring(.48, .66), Ring(.56, .08))
        // +Z is the instep, obtained from heel, toe and ankle. A flat outsole sits below it.
        Form.SHOE -> listOf(Ring(-.61, .06, .15, .02), Ring(-.57, .55, .61, .23), Ring(-.45, .84, .91, .38),
            Ring(-.29, .88, 1.04, .45), Ring(-.13, .86, .98, .39), Ring(.04, .95, .80, .24),
            Ring(.22, 1.04, .63, .11), Ring(.40, .92, .50, .10), Ring(.53, .58, .36, .13), Ring(.58, .08, .09, .15))
        Form.NECK -> listOf(Ring(-.70, .94), Ring(-.44, 1.03), Ring(-.08, .90), Ring(.23, .89), Ring(.51, .77))
        Form.HEAD, Form.NEUTRAL_HEAD -> listOf(Ring(-.50, .09, .17, .25), Ring(-.465, .41, .52, .19),
            Ring(-.38, .66, .75, .12), Ring(-.26, .82, .90, .03), Ring(-.14, .92, .96), Ring(-.055, .96, .96),
            Ring(.02, .96, .99), Ring(.10, .97, 1.02, -.03), Ring(.23, .94, 1.01, -.07),
            Ring(.36, .83, .87, -.07), Ring(.45, .57, .61, -.06), Ring(.49, .28, .31, -.04), Ring(.50, .01))
        Form.ROUND -> (0..14).map { val a = it * PI / 14; Ring(-cos(a), max(.001, sin(a))) }
        Form.STAGE, Form.RACKET -> error("This form has its own mesh")
    }

    private fun point(form: Form, ring: Ring, theta: Double): Point {
        val front = sin(theta)
        val nose = if (form == Form.HEAD && front > 0.0) {
            val relief = when (ring.y) { -.055 -> .22; -.14 -> .09; .02 -> .12; else -> 0.0 }
            relief * front.pow(28.0)
        } else 0.0
        val z = if (form == Form.SHOE) max(front, -.66) else front
        return Point(cos(theta) * ring.width, ring.y, z * ring.depth + ring.front + nose)
    }

    private fun color(form: Form, y: Double, theta: Double) = when (form) {
        Form.SHIRT -> when {
            y < -.32 -> SHORTS
            y < -.28 -> PANEL
            y > .53 -> TRIM
            kotlin.math.abs(cos(theta)) > .92 && y < .40 -> PANEL
            else -> JERSEY
        }
        Form.ARM -> when { y < -.13 -> JERSEY; y < -.10 -> TRIM; else -> SKIN }
        Form.THIGH -> when { y < -.035 -> SHORTS; y < -.015 -> 0x526A78; else -> SKIN }
        Form.CALF -> if (y < .30) SKIN else SOCK
        Form.SHOE -> when { sin(theta) < -.52 -> RUBBER; y < -.29 -> 0xB4C6C3; else -> 0xE1E7E2 }
        else -> SKIN
    }

    // Position, smooth object-space normal, and flat material color, uploaded once per EGL context.
    fun vertices(form: Form): FloatArray {
        if (form == Form.STAGE) return stage()
        if (form == Form.RACKET) return RacketMesh.vertices()
        val rings = rings(form)
        val stride = SLICES + 1
        val positions = Array(rings.size * stride) { i -> point(form, rings[i / stride], i.rem(stride) * 2 * PI / SLICES) }
        val normals = Array(positions.size) { i ->
            val row = i / stride
            val col = i.rem(stride)
            val a = positions[row * stride + (col + SLICES - 1) % SLICES]
            val b = positions[row * stride + (col + 1) % SLICES]
            val lo = positions[maxOf(0, row - 1) * stride + col]
            val hi = positions[minOf(rings.lastIndex, row + 1) * stride + col]
            val tx = b.x - a.x; val tz = b.z - a.z
            val dx = hi.x - lo.x; val dy = hi.y - lo.y; val dz = hi.z - lo.z
            val nx = dy * tz; val ny = dz * tx - dx * tz; val nz = -dy * tx
            val length = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-9)
            Point(nx / length, ny / length, nz / length)
        }
        val data = FloatArray((rings.size - 1) * SLICES * 6 * 9)
        var cursor = 0
        fun vertex(index: Int, color: Int) {
            val p = positions[index]; val n = normals[index]
            data[cursor++] = p.x.toFloat(); data[cursor++] = p.y.toFloat(); data[cursor++] = p.z.toFloat()
            data[cursor++] = n.x.toFloat(); data[cursor++] = n.y.toFloat(); data[cursor++] = n.z.toFloat()
            data[cursor++] = ((color shr 16) and 255) / 255f
            data[cursor++] = ((color shr 8) and 255) / 255f
            data[cursor++] = (color and 255) / 255f
        }
        for (row in 0 until rings.lastIndex) for (col in 0 until SLICES) {
            val a = row * stride + col
            val b = a + stride
            val material = color(form, (rings[row].y + rings[row + 1].y) * .5, (col + .5) * 2 * PI / SLICES)
            vertex(a, material); vertex(b, material); vertex(a + 1, material)
            vertex(a + 1, material); vertex(b, material); vertex(b + 1, material)
        }
        return data
    }

    // Same fixed world grid as the Filament scene; no pose or foot fitting.
    private fun stage(): FloatArray = FloorGrid.vertices()

    const val BACKDROP = 0x172933
}
