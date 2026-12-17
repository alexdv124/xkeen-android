package com.xkeen.android.ui.settings

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.xkeen.android.data.remote.UsbSource

@Composable
internal fun usbPicker(onFile: (UsbSource) -> Unit): () -> Unit {
    val resolver = LocalContext.current.contentResolver
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = runCatching {
                resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: "Архив /opt"
            onFile(UsbSource(name) { checkNotNull(resolver.openInputStream(uri)) { "Выберите файл заново" } })
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}
