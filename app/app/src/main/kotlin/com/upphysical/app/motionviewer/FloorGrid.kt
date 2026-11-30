package com.upphysical.app.motionviewer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/** Fixed virtual display convention, 2 mm below the authored athlete bind sole. This has no
 * pose/foot/time input: raised feet and root motion retain their original clearance. */
internal object FloorGrid {
    const val Y=-.945f
    const val SPACING=.25f
    const val HALF_EXTENT=3f
    const val OPACITY=.65f
    const val DEPTH_WRITE=false
    const val DEPTH_TEST=true

    fun vertices(linearColors: Boolean=false): FloatArray {
        val vertices=ArrayList<Float>()
        fun vertex(x:Float,z:Float,color:Int) {
            vertices.addAll(listOf(x,Y,z,0f,1f,0f))
            for(shift in listOf(16,8,0)) {
                val s=((color shr shift) and 255)/255f
                vertices+=(if(linearColors) if(s<=.04045f)s/12.92f else ((s+.055f)/1.055f).pow(2.4f) else s)
            }
        }
        fun quad(x0:Float,z0:Float,x1:Float,z1:Float,color:Int) {
            vertex(x0,z0,color);vertex(x0,z1,color);vertex(x1,z0,color)
            vertex(x1,z0,color);vertex(x0,z1,color);vertex(x1,z1,color)
        }
        for(i in -12..12) {
            val coordinate=i*SPACING
            val major=i%4==0
            val halfWidth=if(major).004f else .002f
            val color=if(i==0)0x8BA4AF else if(major)0x627F8C else 0x405F6D
            quad(coordinate-halfWidth,-HALF_EXTENT,coordinate+halfWidth,HALF_EXTENT,color)
            quad(-HALF_EXTENT,coordinate-halfWidth,HALF_EXTENT,coordinate+halfWidth,color)
        }
        return vertices.toFloatArray()
    }

    /** Shared vertices packaged for the existing glTF loader; no texture/material compiler or
     * downloaded asset. One translucent, double-sided unlit primitive, no opaque floor plate. */
    fun glb(): ByteBuffer {
        val vertices=vertices(linearColors=true)
        val count=vertices.size/9
        val bytes=vertices.size*4
        val json="""{"asset":{"version":"2.0","generator":"up-physical fixed virtual grid"},"extensionsUsed":["KHR_materials_unlit"],"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"name":"FixedVirtualGrid","mesh":0}],"meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"COLOR_0":2},"material":0,"mode":4}]}],"materials":[{"name":"VirtualGridLines","extensions":{"KHR_materials_unlit":{}},"pbrMetallicRoughness":{"baseColorFactor":[1,1,1,$OPACITY],"metallicFactor":0,"roughnessFactor":1},"alphaMode":"BLEND","doubleSided":true}],"buffers":[{"byteLength":$bytes}],"bufferViews":[{"buffer":0,"byteOffset":0,"byteLength":$bytes,"byteStride":36,"target":34962}],"accessors":[{"bufferView":0,"byteOffset":0,"componentType":5126,"count":$count,"type":"VEC3","min":[-3.004,$Y,-3.004],"max":[3.004,$Y,3.004]},{"bufferView":0,"byteOffset":12,"componentType":5126,"count":$count,"type":"VEC3"},{"bufferView":0,"byteOffset":24,"componentType":5126,"count":$count,"type":"VEC3"}]}""".toByteArray(Charsets.UTF_8)
        val jsonLength=(json.size+3)/4*4
        val buffer=ByteBuffer.allocateDirect(12+8+jsonLength+8+bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0x46546c67).putInt(2).putInt(buffer.capacity())
        buffer.putInt(jsonLength).putInt(0x4e4f534a).put(json)
        repeat(jsonLength-json.size){buffer.put(0x20)}
        buffer.putInt(bytes).putInt(0x004e4942)
        for(value in vertices)buffer.putFloat(value)
        buffer.flip()
        return buffer
    }
}

internal data class FloorGridState(val floorY: Float,val transform: List<Float>,val depthWrite: Boolean,val depthTest: Boolean,val renderables: Int)
