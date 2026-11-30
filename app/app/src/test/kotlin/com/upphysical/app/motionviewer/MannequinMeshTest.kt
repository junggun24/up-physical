package com.upphysical.app.motionviewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MannequinMeshTest {
    @Test fun `all mesh buffers contain finite triangles and unit shading normals`() {
        for (form in Form.entries) {
            val vertices = MannequinMesh.vertices(form)
            assertTrue(vertices.isNotEmpty(), form.name)
            assertEquals(0, vertices.size % 27, form.name)
            for (i in vertices.indices step 9) {
                for (k in 0..2) assertTrue(vertices[i + k].isFinite(), form.name)
                val lengthSquared = (3..5).sumOf { k -> vertices[i + k].toDouble() * vertices[i + k] }
                assertEquals(1.0, lengthSquared, .001, form.name)
                for (k in 6..8) assertTrue(vertices[i + k] in 0f..1f, form.name)
            }
        }
    }

    @Test fun `measured facial orientation adds frontal relief without changing the rear surface`() {
        val front = MannequinMesh.vertices(Form.HEAD)
        val neutral = MannequinMesh.vertices(Form.NEUTRAL_HEAD)
        var strongestRelief = 0f
        for (i in front.indices step 9) {
            val delta = front[i + 2] - neutral[i + 2]
            if (neutral[i + 2] < 0f) assertEquals(0f, delta)
            strongestRelief = maxOf(strongestRelief, delta)
        }
        assertTrue(strongestRelief > .2f)
    }
}
