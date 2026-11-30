package com.upphysical.app.pose

import android.content.Context
import com.upphysical.capture.CaptureManifest

/** Release never accepts test-generator artifacts. No debug assets are consulted. */
internal object DeviceFeatureFixtureTrust {
 fun accepts(context:Context,manifest:CaptureManifest,opened:OpenedMotionArtifact):Boolean=false
}
