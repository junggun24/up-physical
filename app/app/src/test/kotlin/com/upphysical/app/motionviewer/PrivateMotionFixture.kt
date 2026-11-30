package com.upphysical.app.motionviewer

import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import java.util.zip.GZIPInputStream
import org.junit.Assume.assumeTrue

internal fun privateMotionReplay(): MotionPreview {
    val input = object {}.javaClass.getResourceAsStream("/motion/dongjak-20261119.json.gz")
    assumeTrue("Optional local device replay is absent. See src/test/resources/motion/README.md.", input != null)
    return GZIPInputStream(checkNotNull(input)).bufferedReader().use {
        MotionJson.decodeFromString(MotionPreview.serializer(), it.readText())
    }
}
