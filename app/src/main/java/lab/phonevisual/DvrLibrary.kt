package lab.phonevisual

import android.content.ContentUris
import android.content.Intent
import android.provider.MediaStore
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DvrLibrary(version: Int) {
    val context = LocalContext.current
    val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val id = MediaStore.Video.Media._ID
    val name = MediaStore.Video.Media.DISPLAY_NAME
    var clips by remember { mutableStateOf(emptyList<Pair<Long, String>>()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(version) {
        clips = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.query(collection, arrayOf(id, name),
                    "${MediaStore.Video.Media.RELATIVE_PATH} = ?", arrayOf("Movies/PhoneVisual/"),
                    "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) }
                }.orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }
        }
    }
    clips.forEach { (key, title) ->
        OutlinedButton(onClick = {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(ContentUris.withAppendedId(collection, key), "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try { context.startActivity(intent) }
            catch (_: android.content.ActivityNotFoundException) { error = "На устройстве нет проигрывателя MP4" }
        }) { Text(title) }
    }
    error?.let { Text(it) }
}
