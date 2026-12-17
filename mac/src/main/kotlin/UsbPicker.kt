package com.xkeen.android.ui.settings

import androidx.compose.runtime.Composable
import com.xkeen.android.data.remote.UsbSource
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

@Composable
internal fun usbPicker(onFile: (UsbSource) -> Unit): () -> Unit = {
    val dialog = FileDialog(null as Frame?, "Полная копия /opt в формате tar.gz", FileDialog.LOAD)
    try {
        val dir = File(System.getProperty("user.home"), ".xkeen-backups")
        if (dir.isDirectory) dialog.directory = dir.path
        dialog.isVisible = true
        dialog.files.firstOrNull()?.let { file ->
            onFile(UsbSource(file.name) { file.inputStream() })
        }
    } finally { dialog.dispose() }
}
