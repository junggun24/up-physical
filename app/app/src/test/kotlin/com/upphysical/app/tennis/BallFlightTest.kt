package com.upphysical.app.tennis

import kotlin.test.*

class BallFlightTest {
    private val observations = (0 until 7).map { i ->
        val dt = i - 3.6
        val x = if (dt < 0) 90.0 else 90.0 + 22 * dt
        val y = if (dt < 0) 77.0 + 3 * dt else 77.0
        MovingSpot(x, y, 42, 8, 7)
    }
    private val racket = EquipmentBox(.22f,.31f,.34f,.44f,.8f)
    private fun scene(racketSeen: Boolean = true) = observations.mapIndexed { i,b ->
        FlightFrame(i*16_667L, listOf(b), if (racketSeen) racket else null)
    }
    @Test fun requiresUniqueSharpTurnAtRacket() {
        val hit = assertNotNull(flightImpact(scene(), 300, 200))
        assertEquals(50_001L, hit.fromUs)
        assertTrue(kotlin.math.abs(hit.x - .3f) < .006f)
        assertEquals(7, hit.flight.size)
        assertNull(flightImpact(scene(false),300,200))
        assertNull(flightImpact(scene().map { it.copy(spots=it.spots + it.spots.first().copy(y=it.spots.first().y+11)) },300,200))
        assertNull(flightImpact(scene().drop(1),300,200))
        assertNull(flightImpact(scene().mapIndexed { i, f -> f.copy(spots=listOf(MovingSpot(30.0+i*7,40.0,42,8,7))) },300,200))
    }
    @Test fun sevenExposuresIncludeTheirFirstAndLastMovingBall() {
        val width = 300
        val height = 200
        val planes = observations.map { spot ->
            ShortArray(width * height) { 80 }.also { plane ->
                for (dy in -3..3) for (dx in -3..3) {
                    if (dx * dx + dy * dy <= 10) {
                        plane[(spot.y.toInt() + dy) * width + spot.x.toInt() + dx] = 476
                    }
                }
            }
        }
        val times = scene().map { it.us }
        val rackets = List(times.size) { racket }
        assertNotNull(flightFromPlanes(planes, times, rackets, width, height))
        assertNull(flightFromPlanes(List(times.size) { planes.first() }, times, rackets, width, height))
    }

}
