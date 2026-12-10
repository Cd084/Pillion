package ca.pillion.ride

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.content.ContextCompat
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

    /** A big square icon for the car: a white symbol on a coloured rounded square
     *  (no square when [colour] is transparent). */
    fun tile(context: Context, res: Int, colour: Int, size: Int = 256): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val r = size * 0.22f
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colour })
        ContextCompat.getDrawable(context, res)?.mutate()?.let { d ->
            d.setTint(Color.WHITE)
            val pad = (size * 0.234f).toInt()
            d.setBounds(pad, pad, size - pad, size - pad)
            d.draw(canvas)
        }
        return bmp
    }
}
