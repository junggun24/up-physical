package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal data class RigTransform(val rotation: Basis, val position: Vec3) {
    fun compose(child: RigTransform) = RigTransform(rotation.compose(child.rotation), position + rotation.world(child.position))
    fun point(local: Vec3) = position + rotation.world(local)
    companion object {
        fun read(m: FloatArray): RigTransform {
            fun column(k: Int) = Vec3(m[k].toDouble(), m[k+1].toDouble(), m[k+2].toDouble())
            return RigTransform(Basis(column(0), column(4), column(8)), column(12))
        }
    }
}
internal fun Basis.compose(other: Basis) = Basis(world(other.x), world(other.y), world(other.z))
internal fun Basis.transpose() = Basis(Vec3(x.x,y.x,z.x), Vec3(x.y,y.y,z.y), Vec3(x.z,y.z,z.z))
internal fun Basis.angularDistance(b: Basis) = acos(((x.dot(b.x) + y.dot(b.y) + z.dot(b.z) - 1) * .5).coerceIn(-1.0,1.0))
internal fun Basis.mix(b: Basis, t: Double): Basis {
    if (t <= 0) return this
    if (t >= 1) return b
    val d = b.relativeTo(this)
    val angle = angularDistance(b)
    if (angle < 1e-6) return this
    val axis = if (PI - angle > .0001) Vec3(d.y.z-d.z.y,d.z.x-d.x.z,d.x.y-d.y.x).normalized() else null
    val turn = axis ?: listOf(d.x + Basis.identity.x, d.y + Basis.identity.y, d.z + Basis.identity.z)
        .maxBy { it.length() }.normalized() ?: return this
    return rotate(world(turn), angle*t)
}
internal fun List<Double>.quantile(q: Double): Double {
    val ordered = sorted()
    val i = (size - 1) * q
    val n = i.toInt()
    return ordered[n] + (ordered[ceil(i).toInt()] - ordered[n]) * (i-n)
}
internal fun List<Vec3>.medianPoint() = Vec3(map { it.x }.quantile(.5),map { it.y }.quantile(.5),map { it.z }.quantile(.5))

/** Read the authored rest skeleton and rigid outsole of the very GLB that is rendered. */
internal class LandingRig(val rest: Map<String, Vec3>, val soles: List<List<Vec3>>) {
    val retarget = AthleteRetarget(rest)
    val anatomy = AthleteAnatomy(rest)
    companion object {
        fun read(bytes: ByteArray): LandingRig {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(buf.getInt(0) == 0x46546c67 && buf.getInt(4) == 2)
            val size = buf.getInt(12)
            val doc = Json.parseToJsonElement(String(bytes,20,size,Charsets.UTF_8)).jsonObject
            val nodes = doc.getValue("nodes").jsonArray.map { it.jsonObject }
            val names = nodes.map { it.getValue("name").jsonPrimitive.content }
            val rest = nodes.mapIndexed { i,node ->
                val t = node["translation"]?.jsonArray?.map { it.jsonPrimitive.double }
                names[i] to if (t == null) Vec3.ZERO else Vec3(t[0],t[1],t[2])
            }.toMap()
            val attrs = doc.getValue("meshes").jsonArray[0].jsonObject.getValue("primitives").jsonArray[0]
                .jsonObject.getValue("attributes").jsonObject
            val skin = doc.getValue("skins").jsonArray[0].jsonObject
            val joints = skin.getValue("joints").jsonArray.map { names[it.jsonPrimitive.int] }
            val accessors = doc.getValue("accessors").jsonArray
            val views = doc.getValue("bufferViews").jsonArray
            fun accessor(index: Int, dims: Int): Access {
                val a = accessors[index].jsonObject
                val v = views[a.getValue("bufferView").jsonPrimitive.int].jsonObject
                val type = a.getValue("componentType").jsonPrimitive.int
                val width = when(type) { 5121 -> 1; 5123 -> 2; 5126 -> 4; else -> error("Unsupported athlete attribute") }
                val offset = 28 + size + (v["byteOffset"]?.jsonPrimitive?.int ?: 0) + (a["byteOffset"]?.jsonPrimitive?.int ?: 0)
                return Access(buf, offset, v["byteStride"]?.jsonPrimitive?.int ?: dims*width, width, a.getValue("count").jsonPrimitive.int)
            }
            val p = accessor(attrs.getValue("POSITION").jsonPrimitive.int,3)
            val js = accessor(attrs.getValue("JOINTS_0").jsonPrimitive.int,4)
            val w = accessor(attrs.getValue("WEIGHTS_0").jsonPrimitive.int,4)
            val inv = accessor(skin.getValue("inverseBindMatrices").jsonPrimitive.int,16)
            val soles = listOf("LeftFoot","RightFoot").map { name ->
                val index = joints.indexOf(name)
                require(index >= 0)
                val rigid = mutableSetOf<Vec3>()
                for (i in 0 until p.count) {
                    var weight = 0.0
                    for (k in 0..3) if (js.at(i,k).toInt() == index) weight += w.at(i,k)
                    if (weight > .99999) rigid.add(Vec3(p.at(i,0),p.at(i,1),p.at(i,2)))
                }
                val minY = rigid.minOf { it.y }
                val inverse = RigTransform.read(FloatArray(16) { inv.at(index,it).toFloat() })
                rigid.filter { it.y <= minY + .004 }.map { inverse.point(it) }.also { require(it.size >= 3) }
            }
            return LandingRig(rest,soles)
        }
    }
    private class Access(val buf: ByteBuffer, val offset: Int, val stride: Int, val width: Int, val count: Int) {
        fun at(i: Int,k: Int): Double {
            val j = offset+i*stride+k*width
            return when(width) { 1 -> (buf[j].toInt() and 255).toDouble()
                2 -> (buf.getShort(j).toInt() and 65535).toDouble()
                else -> buf.getFloat(j).toDouble() }
        }
    }
}
