package com.gb4pc.e2e.visual

data class Rgb(
    val r: Int,
    val g: Int,
    val b: Int,
) {
    companion object {
        val BLUE = Rgb(0x15, 0x65, 0xC0)
        val YELLOW = Rgb(0xFF, 0xD6, 0x00)
        val GREEN = Rgb(0x00, 0xC8, 0x53)

        /** The mock camera's pause control during a mock recording (issue #1500). */
        val PAUSE_CONTROL = Rgb(0xD5, 0x00, 0xF9)

        /** The same control once a tap has reached it. */
        val PAUSED_CONTROL = Rgb(0xFF, 0x6D, 0x00)
    }
}
