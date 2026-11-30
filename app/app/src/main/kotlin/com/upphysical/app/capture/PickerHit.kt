package com.upphysical.app.capture

internal data class PickerBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal fun personAt(x: Float, y: Float, people: List<PickerBox>): Int? = people.indices.singleOrNull { index ->
    val box = people[index]
    x in box.left..box.right && y in box.top..box.bottom
}
