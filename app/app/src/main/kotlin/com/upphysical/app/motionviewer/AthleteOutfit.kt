package com.upphysical.app.motionviewer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.pow

internal enum class AthleteOutfit(val key: String, val label: String, val main: Int, val side: Int, val collar: Int) {
    Original("mint", "기본 민트", 0x298A86, 0x17686C, 0x184C51),
    Navy("navy", "네이비", 0x345AA0, 0x243F70, 0x1E3256),
    Coral("coral", "코랄", 0xCE6155, 0x9B433D, 0x74302E);

    companion object { fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: Original }
}

private const val ATHLETE_SHA256 = "40ff11d5423b33c3e0a1cd1c6f1d2b8dc3f99461221dc0c07c3d7e48684ea6f7"

/** Copy the pinned local asset and change only its three known shirt COLOR_0 palette entries.
 * Geometry, skin, other clothing, skeleton and corrective morphs remain byte-for-byte unchanged.
 */
internal fun recolourAthlete(original: ByteArray, outfit: AthleteOutfit): ByteArray {
    require(original.size in 20..(4 * 1024 * 1024)) { "Unexpected athlete asset size" }
    val sha = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it.toInt() and 255) }
    require(sha == ATHLETE_SHA256) { "Outfit palette requires the pinned athlete asset" }
    val source = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN)
    require(source.getInt(0) == 0x46546c67 && source.getInt(4) == 2 && source.getInt(8) == original.size)
    val jsonBytes = source.getInt(12)
    require(jsonBytes in 2..65_536 && jsonBytes % 4 == 0 && source.getInt(16) == 0x4e4f534a)
    val binaryHeader = 20 + jsonBytes
    require(binaryHeader + 8 <= original.size && source.getInt(binaryHeader + 4) == 0x004e4942)
    val binaryStart = binaryHeader + 8
    val binaryBytes = source.getInt(binaryHeader)
    require(binaryBytes >= 0 && binaryBytes.toLong() + binaryStart == original.size.toLong())
    val json = Json.parseToJsonElement(original.decodeToString(20, 20 + jsonBytes)).jsonObject
    val mesh = json.getValue("meshes").jsonArray.single().jsonObject
    val attributes = mesh.getValue("primitives").jsonArray.single().jsonObject.getValue("attributes").jsonObject
    val accessor = json.getValue("accessors").jsonArray[attributes.getValue("COLOR_0").jsonPrimitive.int].jsonObject
    require(accessor.getValue("componentType").jsonPrimitive.int == 5126 && accessor.getValue("type").jsonPrimitive.content == "VEC3")
    require("sparse" !in accessor && "normalized" !in accessor)
    val count = accessor.getValue("count").jsonPrimitive.int
    require(count in 1..100_000)
    val view = json.getValue("bufferViews").jsonArray[accessor.getValue("bufferView").jsonPrimitive.int].jsonObject
    require(view.getValue("buffer").jsonPrimitive.int == 0 && "byteStride" !in view)
    val viewOffset = view["byteOffset"]?.jsonPrimitive?.int ?: 0
    val accessorOffset = accessor["byteOffset"]?.jsonPrimitive?.int ?: 0
    val viewBytes = view.getValue("byteLength").jsonPrimitive.int
    require(viewOffset >= 0 && accessorOffset >= 0 && viewBytes >= 0)
    require(accessorOffset.toLong() + count * 12L <= viewBytes && viewOffset.toLong() + viewBytes <= binaryBytes)
    val start = binaryStart + viewOffset + accessorOffset
    val copy = original.copyOf()
    if (outfit == AthleteOutfit.Original) return copy
    fun linear(rgb: Int): List<Float> = listOf(16, 8, 0).map { shift ->
        val value = ((rgb shr shift) and 255) / 255.0
        (if (value < .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)).toFloat()
    }
    val replacements = mapOf(linear(0x298A86) to linear(outfit.main), linear(0x17686C) to linear(outfit.side),
        linear(0x184C51) to linear(outfit.collar))
    val target = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
    var changed = 0
    repeat(count) { vertex ->
        val offset = start + vertex * 12
        val rgb = (0..2).map { source.getFloat(offset + it * 4) }
        replacements[rgb]?.let { replacement ->
            replacement.forEachIndexed { channel, value -> target.putFloat(offset + channel * 4, value) }
            changed++
        }
    }
    require(changed == 1_427) { "Pinned shirt palette layout changed" }
    return copy
}
