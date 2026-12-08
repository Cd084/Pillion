package ca.pillion.ride

import ca.pillion.R
import ca.pillion.data.HaButton

/** Colours and icons shared by the car tiles and the phone's riding screen (ARGB). */
object Look {
    const val GREEN = 0xFF16A34A.toInt()
    const val RED = 0xFFDC2626.toInt()
    const val AMBER = 0xFFF59E0B.toInt()
    const val BLUE = 0xFF2563EB.toInt()
    const val SLATE = 0xFF475569.toInt()
    const val DARK = 0xFF374151.toInt()

    fun iconFor(b: HaButton) = when (b.entity_id.substringBefore('.')) {
        "cover" -> R.drawable.ic_garage
        "light" -> R.drawable.ic_light
        "lock" -> R.drawable.ic_lock
        "script", "scene", "button" -> R.drawable.ic_play
        else -> if ("light" in b.entity_id || "lamp" in b.entity_id) R.drawable.ic_light else R.drawable.ic_power
    }

    /** Amber when on / open, blue while moving, dark when Home Assistant can't tell. */
    fun colourFor(b: HaButton) = when (b.state) {
        "on", "open", "unlocked" -> AMBER
        "opening", "closing", "locking", "unlocking" -> BLUE
        "unavailable", "unknown" -> DARK
        else -> SLATE
    }
}
