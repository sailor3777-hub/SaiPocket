package io.saipocket.app

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.saipocket.core.isImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class AttachmentPicker(val files: () -> Unit, val gallery: () -> Unit, val camera: () -> Unit)

/** [done] closes the menu; its text is a problem to show, or empty. */
@Composable
fun rememberAttachmentPicker(engine: Engine, done: (String) -> Unit): AttachmentPicker {
    // saved: Android may kill the app while the camera is in front
    var photo by rememberSaveable { mutableStateOf<Uri?>(null) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { engine.attach(it) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICTURES)) { engine.attach(it) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken -> if (taken) photo?.let { engine.attach(listOf(it)) } }

    fun open(what: String, launch: () -> Unit) = done(try {
        launch()
        ""
    } catch (_: ActivityNotFoundException) {
        "This phone has no app for $what"
    })
    return AttachmentPicker(
        { open("files") { files.launch(arrayOf("*/*")) } },
        { open("pictures") { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } },
        { open("photos") { engine.newPhoto().let { photo = it; camera.launch(it) } } },
    )
}

private const val MAX_PICTURES = 4

@Composable
fun AttachmentLine(path: String, button: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val picture by produceState<ImageBitmap?>(null, path) {
            if (isImage(path)) value = withContext(Dispatchers.IO) { Attachments.thumbnail(path, 240)?.asImageBitmap() }
        }
        picture?.let { Image(it, File(path).name, Modifier.size(64.dp).display().padding(2.dp), contentScale = ContentScale.Crop) } ?: Led(true)
        BasicText(File(path).name, Modifier.weight(1f).padding(horizontal = 10.dp), Carbon.mono.copy(color = Carbon.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
        button()
    }
}