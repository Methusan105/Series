package ai.particle.series

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.widget.TextView

/**
 * The site's palette and curves, lifted from assets/css/player.css so the app and
 * the page are one design instead of two that happen to be dark. Everything in
 * the app is built in code, so these are the only style definitions there are.
 */
object Ui {
    const val BG = 0xFF000000.toInt()
    const val PANEL = 0xFF141414.toInt()
    const val GLASS = 0x14FFFFFF
    const val BORDER = 0x2EFFFFFF
    const val ACCENT = 0xFFE50914.toInt()
    const val TEXT = 0xFFE5E5E5.toInt()
    const val MUTED = 0xFFA5A5A5.toInt()
    // On the player's translucent bar the muted grey sits too close to the film
    // behind it, so the chrome uses a lighter one.
    const val CHROME_MUTED = 0xFFBEBEBE.toInt()

    fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** The rounded, bordered surface every card and button on the site is made of. */
    fun surface(context: Context, color: Int = PANEL, radius: Float = 16f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(context, radius).toFloat()
            setStroke(dp(context, 1f).coerceAtLeast(1), BORDER)
        }

    fun pill(context: Context, color: Int = GLASS): GradientDrawable =
        surface(context, color, 999f)

    fun label(context: Context, text: String, size: Float, color: Int = TEXT): TextView =
        TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    fun time(seconds: Long): String {
        val total = seconds.coerceAtLeast(0L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val rest = total % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, rest)
        else "%d:%02d".format(minutes, rest)
    }

    fun size(bytes: Long): String =
        if (bytes >= 1_000_000_000L) "%.2f GB".format(bytes / 1_000_000_000.0)
        else "%.0f MB".format(bytes / 1_000_000.0)
}
