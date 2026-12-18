package autopost.desktop

import java.awt.Frame

/** Restores a minimised window and brings it in front of other windows. */
fun Frame.bringToFront() {
    if (extendedState and Frame.ICONIFIED != 0) {
        extendedState = extendedState and Frame.ICONIFIED.inv()
    }
    isVisible = true
    // Windows refuses toFront() from a background process; a brief always-on-top works around that.
    isAlwaysOnTop = true
    toFront()
    requestFocus()
    isAlwaysOnTop = false
}
