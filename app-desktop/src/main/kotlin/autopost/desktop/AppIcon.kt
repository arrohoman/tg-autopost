package autopost.desktop

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter

/** Plain placeholder icon for the window and tray: a calendar card. Uses no third-party logo. */
class AppIcon : Painter() {
    override val intrinsicSize: Size = Size(ICON_SIZE, ICON_SIZE)

    @Suppress("MagicNumber") // Icon geometry as fractions of the icon size.
    override fun DrawScope.onDraw() {
        val w = size.width
        val h = size.height
        drawRoundRect(color = Teal, cornerRadius = CornerRadius(w * 0.2f))
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(w * 0.22f, h * 0.28f),
            size = Size(w * 0.56f, h * 0.48f),
            cornerRadius = CornerRadius(w * 0.06f),
        )
        drawRect(color = Teal, topLeft = Offset(w * 0.22f, h * 0.28f), size = Size(w * 0.56f, h * 0.1f))
    }

    private companion object {
        const val ICON_SIZE = 32f
        val Teal = Color(0xFF00796B)
    }
}
