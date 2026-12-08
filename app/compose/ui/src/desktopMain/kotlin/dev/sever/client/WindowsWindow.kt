package dev.sever.client

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposeWindow
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import javax.swing.SwingUtilities

internal object WindowsWindow {
    // 1 for the primary client, 0 after notifying it, or -1 if the event is unavailable.
    external fun claimInstance(): Int
    external fun waitForActivation(): Boolean
    external fun bind(handle: Long): Long
    external fun unbind(frame: Long)
    external fun foreground(frame: Long)
    external fun style(frame: Long, dark: Boolean, background: Int, foreground: Int)
}

@Composable
internal fun rememberWindowsFrame(window: ComposeWindow): Long {
    var frame by remember(window) { mutableLongStateOf(0L) }
    DisposableEffect(window) {
        var disposed = false
        fun update() {
            if (disposed) return
            if (window.isDisplayable) {
                if (frame == 0L) frame = WindowsWindow.bind(window.windowHandle)
            } else if (frame != 0L) {
                WindowsWindow.unbind(frame)
                frame = 0L
            }
        }
        val listener = HierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L) {
                SwingUtilities.invokeLater(::update)
            }
        }
        window.addHierarchyListener(listener)
        SwingUtilities.invokeLater(::update)
        onDispose {
            disposed = true
            window.removeHierarchyListener(listener)
            if (frame != 0L) WindowsWindow.unbind(frame)
        }
    }
    return frame
}
