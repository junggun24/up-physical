package com.upphysical.app.tennis

import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TennisEquipmentGeometryTest {
    private val pose = MutableList(33) { MotionLandmark(.5,.5,0.0,0.0) }.apply {
        for ((i,x,y) in listOf(Triple(11,.40,.40),Triple(12,.60,.40),Triple(23,.45,.65),
            Triple(24,.55,.65),Triple(15,.25,.48),Triple(16,.65,.35))) {
            this[i] = MotionLandmark(x,y,0.0,.90)
        }
    }

    @Test fun bindsToSelectedWristAndRejectsDistantHigherScore() {
        val scene = checkNotNull(TennisSearch.from(1000,800,pose))
        val racket = EquipmentBox(.64f,.18f,.75f,.34f,.72f)
        val far = EquipmentBox(.79f,.67f,.97f,.78f,.95f)
        val ball = EquipmentBox(.75f,.18f,.76f,.19f,.8f)
        val result = scene.select(listOf(racket, far),listOf(ball))
        assertEquals(racket,result.racket)
        assertEquals(16,result.wristIndex)
        assertEquals(ball,result.ball)
    }

    @Test fun estimatesHeadTowardFarHalfOnlyWithDirectionalEvidence() {
        val equipment = TennisEquipment(EquipmentBox(.64f,.18f,.76f,.38f,.72f), null, 16)
        val head = checkNotNull(equipment.estimatedHead(pose, 1000, 800))
        kotlin.test.assertTrue(head.x in .70f.. .76f && head.y in .18f.. .28f)
        assertEquals(16, head.wristIndex)
        val centered = pose.toMutableList().apply { this[16] = MotionLandmark(.70,.28,0.0,.95) }
        assertNull(equipment.estimatedHead(centered, 1000, 800))
        assertNull(equipment.estimatedHead(null, 1000, 800))
    }

    @Test fun shortSceneDropsIsolatedSideSwapButKeepsMeasuredBoxAndLeftHandedSwings() {
        val measured = EquipmentBox(.6f,.3f,.72f,.48f,.75f)
        val frames = listOf(15,15,16,15,15).map { TennisEquipment(measured, null, it) }
        val agreed = frames.consistentRacketHands()
        assertEquals(listOf(15,15,null,15,15), agreed.map { it.wristIndex })
        assertEquals(measured, agreed[2].racket)
        assertEquals(frames.take(2), frames.take(2).consistentRacketHands())
    }

    @Test fun isolatedBallOnApproachIsAvailableForTrajectoryButAmbiguousBallsAreOmitted() {
        val search = checkNotNull(TennisSearch.from(1000,800,pose))
        val ball = EquipmentBox(.65f,.16f,.66f,.17f,.76f)
        val other = EquipmentBox(.58f,.20f,.59f,.21f,.83f)
        assertEquals(TennisEquipment(null,ball,null),search.select(emptyList(),listOf(ball)))
        assertNull(search.select(emptyList(),listOf(ball,other)).ball)
    }

    @Test fun corroboratesObservedServeBoxesWithoutBridgingMissingOrWrongHands() {
        val width = 984
        val height = 660
        fun observed(t: Long, l: Int, top: Int, r: Int, b: Int, score: Float,
            wrist: Int?, rightX: Int, rightY: Int): RacketEvidence {
            val pts = pose.toMutableList().apply {
                for (i in listOf(11,12)) this[i] = this[i].copy(y=.50)
                for (i in listOf(23,24)) this[i] = this[i].copy(y=.59)
                this[15] = MotionLandmark(.33,.68,0.0,.6)
                this[16] = MotionLandmark(rightX/984.0,rightY/660.0,0.0,.99)
            }
            val box = EquipmentBox(l/984f,top/660f,r/984f,b/660f,score)
            return RacketEvidence(t,TennisEquipment(box,null,wrist),pts)
        }
        val before = observed(0,186,324,248,363,.78f,16,276,336)
        val at = observed(16_667,217,259,280,298,.59f,null,294,327)
        val after = observed(33_333,307,264,325,319,.281f,16,309,326)
        val end = observed(50_000,325,258,386,328,.59f,16,322,333)
        val cases = listOf(before,at,after,end)
        val result = cases.corroborateRacketHands(width,height)
        for (i in 1..2) {
            assertEquals(16,result[i].estimatedHead(cases[i].points,width,height)?.wristIndex)
            assertEquals(cases[i].equipment.racket,result[i].racket)
        }
        assertNull(listOf(before,at).corroborateRacketHands(width,height)[1].wristIndex)
        assertNull(listOf(before,at.copy(equipment = TennisEquipment(null,null,null)),end)
            .corroborateRacketHands(width,height)[1].racket)
        val conflicted = at.copy(equipment = at.equipment.copy(wristIndex=15))
        assertNull(listOf(before,conflicted,after,end).corroborateRacketHands(width,height)[1].wristIndex)
        val ambiguous = at.copy(points = at.points!!.toMutableList().apply { this[15] = this[16] })
        assertNull(listOf(before,ambiguous,end).corroborateRacketHands(width,height)[1].wristIndex)
        assertNull(listOf(before,at,end.copy(us=100_000)).corroborateRacketHands(width,height)[1].wristIndex)
    }

    @Test fun missingHandsAndUnrelatedTargetsProduceNoEquipment() {
        val nearby = EquipmentBox(.78f,.25f,.93f,.33f,.85f)
        assertEquals(TennisEquipment(nearby,null,null),
            checkNotNull(TennisSearch.from(1000,800,pose)).select(listOf(nearby),emptyList()))
        assertNull(TennisSearch.from(1000,800,pose.map { it.copy(visibility=.1) }))
        val scene = checkNotNull(TennisSearch.from(1000,800,pose))
        val racket = EquipmentBox(.80f,.78f,.91f,.89f,.80f)
        assertEquals(TennisEquipment(null,null,null),scene.select(listOf(racket),emptyList()))
    }

    @Test fun retriesANarrowerCropAtTheSameSourceFrameWhenTheUsualCropMisses() {
        // Native 15.996200 s. The Android model's usual crop finds the hoop but leaves
        // the hand unresolved. The tighter crop provides a box whose axis can be estimated.
        val width = 1080
        val height = 1920
        val points = MutableList(33) { MotionLandmark(.5,.5,0.0,0.0) }.apply {
            this[11] = MotionLandmark(.6358248,.4687025,0.0,.9999)
            this[12] = MotionLandmark(.5320894,.4786552,0.0,.9999)
            this[15] = MotionLandmark(.7194059,.4656017,0.0,.9919)
            this[16] = MotionLandmark(.4208048,.5333557,0.0,.9905)
            this[23] = MotionLandmark(.6199448,.5488070,0.0,.9999)
            this[24] = MotionLandmark(.5639713,.5506208,0.0,.9998)
        }
        val search = checkNotNull(TennisSearch.from(width,height,points))
        val prior = search.select(listOf(EquipmentBox(.22886285f,.5577637f,.34003907f,.6083252f,.50f)),emptyList())
        assertNull(prior.estimatedHead(points,width,height))
        val candidate = EquipmentBox(.25833333f,.54303384f,.41249758f,.6087565f,.50f)
        val crop = checkNotNull(search.narrowerRacketSearch(prior,points))
        assertEquals(673,crop.side)
        assertTrue(crop.x > search.x && crop.x + crop.side < search.x + search.side)
        assertTrue(crop.y > search.y && crop.y + crop.side < search.y + search.side)
        val recovered = checkNotNull(crop.racketFromNarrowerCrop(listOf(candidate),points))
        assertEquals(candidate,recovered.racket)
        assertEquals(16,recovered.estimatedHead(points,width,height)?.wristIndex)
        assertNull(recovered.ball)
        assertNull(search.narrowerRacketSearch(recovered,points))
        assertNull(crop.racketFromNarrowerCrop(listOf(candidate.copy(score = .43f)),points))
    }
}
