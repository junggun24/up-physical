package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import java.io.File
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.*

class AthleteAnatomyTest {
    private val model = LandingRig.read(File("src/main/assets/athlete.glb").readBytes())
    private val axes = Basis.identity

    private fun pose(vararg values: Pair<String, Basis>) = AthleteRetarget.Result(
        values.toMap().let { overrides -> AthleteRetarget.names.associateWith { name ->
            (overrides[name] ?: axes).matrix(model.rest.getValue(name))
        } }, FloatArray(4),
    )

    @Test fun forwardKneeRequiresAVisibleShoeAndKeepsItsFacingDirection() {
        val thighAxis = model.rest.getValue("LeftShin")
        val shinAxis = model.rest.getValue("LeftFoot")
        val down = axes.y * -1.0
        val thigh = axes.aim(thighAxis, down)
        fun withBend(degrees: Double): AthleteRetarget.Result {
            val angle = Math.toRadians(degrees)
            val tibia = down * cos(angle) + axes.z * sin(angle)
            val shin = axes.aim(shinAxis, thigh.local(tibia))
            return pose("LeftThigh" to thigh, "LeftShin" to shin, "LeftFoot" to thigh.compose(shin).transpose())
        }
        fun shin(result: AthleteRetarget.Result) = RigTransform.read(result.transforms.getValue("LeftShin")).rotation
        fun foot(result: AthleteRetarget.Result) = RigTransform.read(result.transforms.getValue("LeftFoot")).rotation
        fun direction(result: AthleteRetarget.Result) = thigh.compose(shin(result)).world(shinAxis).normalized()!!

        val forward = withBend(45.0)
        assertSame(forward, model.anatomy.constrain(forward))
        val adjusted = model.anatomy.constrain(forward,mapOf(0 to 1.0))
        assertEquals(45.0, Math.toDegrees(asin(direction(forward).z)), .001)
        assertTrue(Math.toDegrees(asin(direction(adjusted).z)) in 13.0..21.01)
        assertTrue(thigh.compose(shin(adjusted)).compose(foot(adjusted)).angularDistance(axes)<.001)
        val lessCertain = model.anatomy.constrain(forward,mapOf(0 to .72))
        assertTrue(Math.toDegrees(asin(direction(lessCertain).z)) in 21.01..44.99)
        assertSame(forward, model.anatomy.constrain(forward,mapOf(0 to .6)))
        val healthyFlexion = withBend(-112.0)
        assertSame(healthyFlexion, model.anatomy.constrain(healthyFlexion,mapOf(0 to 1.0)))
    }

    @Test fun elbowAtTheAssetLimitKeepsOrdinaryMotionAndRestrainsOnlyTheExcess() {
        val a = model.rest.getValue("LeftForearm").normalized()!!
        val b = model.rest.getValue("LeftHand").normalized()!!
        val side = a.cross(axes.y).normalized()!!
        fun at(degrees: Double): AthleteRetarget.Result {
            val angle = Math.toRadians(degrees)
            return pose("LeftForearm" to axes.aim(b,a*cos(angle)+side*sin(angle)))
        }
        val natural = at(146.0)
        assertSame(natural,model.anatomy.constrain(natural))
        val folded = model.anatomy.constrain(at(172.0))
        val direction = RigTransform.read(folded.transforms.getValue("LeftForearm")).rotation.world(b)
        assertTrue(Math.toDegrees(acos(a.dot(direction).coerceIn(-1.0,1.0))) < 166.01)
    }

    @Test fun nearOppositeHeadAxesConvergeWithoutAnArtificialHalfTurn() {
        fun poseAt(degrees: Double) = pose("Head" to axes.rotate(axes.y, Math.toRadians(degrees)))
        val lookingAside = poseAt(90.0)
        assertSame(lookingAside, model.anatomy.constrain(lookingAside))
        fun head(degrees: Double) = RigRotation.fromMatrix(model.anatomy.constrain(poseAt(degrees)).transforms.getValue("Head"))
        assertTrue(head(179.9).distance(head(-179.9)) < .001)
        assertTrue(head(145.0).distance(RigRotation.identity) <= Math.toRadians(130.01))
    }
}
