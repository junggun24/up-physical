package com.upphysical.app.motionviewer

import kotlin.math.*
import java.nio.ByteOrder
import kotlinx.serialization.json.*
import kotlin.test.*

class GridFloorTest {
    @Test fun stageIsAFixedFlatWorldFloorImmediatelyBelowTheAuthoredRestSole() {
        val mesh=MannequinMesh.vertices(Form.STAGE)
        assertTrue(mesh.isNotEmpty())
        for(i in mesh.indices step 9) assertEquals(-.945f,mesh[i+1],1e-6f)
        // The authored athlete bind mesh minimum is -0.942997932 m. This is a fixed
        // display convention; movement, confidence, feet and playhead do not enter it.
        assertTrue(-.942997932- mesh[1] in .001.. .003)
    }
    @Test fun everyFloorTriangleBelongsToAThinAxisAlignedLineAndNeverAnOpaquePlate() {
        val mesh=MannequinMesh.vertices(Form.STAGE)
        for(i in mesh.indices step 27) {
            val x=listOf(mesh[i],mesh[i+9],mesh[i+18]);val z=listOf(mesh[i+2],mesh[i+11+0],mesh[i+20])
            val dx=x.max()-x.min();val dz=z.max()-z.min()
            assertTrue(min(dx,dz)<=.009f,"Each triangle must be part of a thin grid line")
            assertTrue(max(dx,dz)>=5.99f)
            val ax=mesh[i+9]-mesh[i];val az=mesh[i+11]-mesh[i+2]
            val bx=mesh[i+18]-mesh[i];val bz=mesh[i+20]-mesh[i+2]
            assertTrue(az*bx-ax*bz>0,"Floor triangles face world +Y")
        }
    }
    @Test fun filamentAssetContainsTheSameGridWithoutSkinOrAnimationAndUsesTranslucentUnlitMaterial() {
        val buffer=FloorGrid.glb().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x46546c67,buffer.getInt(0));assertEquals(buffer.capacity(),buffer.getInt(8))
        val size=buffer.getInt(12);val json=ByteArray(size);buffer.position(20);buffer.get(json)
        val doc=Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject
        assertNull(doc["skins"]);assertNull(doc["animations"])
        val material=doc.getValue("materials").jsonArray.single().jsonObject
        assertEquals("BLEND",material.getValue("alphaMode").jsonPrimitive.content)
        assertNotNull(material.getValue("extensions").jsonObject["KHR_materials_unlit"])
        val plain=FloorGrid.vertices();val offset=28+size
        for(i in plain.indices step 9) for(k in 0..5) assertEquals(plain[i+k],buffer.getFloat(offset+(i+k)*4))
        assertTrue(buffer.capacity()<32_768,"Grid must remain a small local geometry asset")
        assertFalse(FloorGrid.DEPTH_WRITE);assertTrue(FloorGrid.DEPTH_TEST)
    }

}
