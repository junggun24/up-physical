package com.upphysical.app.tennis.match

/** Decoder readiness is different from evidence that the selected frame was rendered. */
internal data class ManualFrameGate(val ready: Boolean=false,val rendered: Boolean=false) {
    val canMark: Boolean get()=ready && rendered
    fun onReady(value: Boolean)=copy(ready=value)
    fun onFrameRendered()=copy(rendered=true)
    fun onSeek()=copy(rendered=false)
    fun onError()=ManualFrameGate()
}
