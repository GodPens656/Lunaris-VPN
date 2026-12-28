package dev.sever.client

import java.awt.EventQueue
import java.awt.KeyboardFocusManager
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/** Select paths as data only. Neither the UI nor the privileged service launches the chosen files. */
internal fun chooseLocalExecutables(result: (List<String>) -> Unit) {
    EventQueue.invokeLater {
        val chooser = JFileChooser().apply {
            dialogTitle = "Приложения без VPN"
            fileSelectionMode = JFileChooser.FILES_ONLY
            isMultiSelectionEnabled = true
            isAcceptAllFileFilterUsed = false
            fileFilter = FileNameExtensionFilter("Приложения Windows (*.exe)", "exe")
        }
        val parent = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) {
            result(chooser.selectedFiles.map { it.absolutePath })
        }
    }
}
