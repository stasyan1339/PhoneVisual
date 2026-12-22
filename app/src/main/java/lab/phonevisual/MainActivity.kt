package lab.phonevisual

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.*
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.nio.ByteBuffer

internal object Native {
    init { System.loadLibrary("phonevisual") }
    external fun video(image: IntArray, pal: Boolean, frame: Int)
    external fun probe(fd: Int): String
    external fun synthesize(buffer: ByteBuffer, start: Long, count: Int, rate: Int, ofdm: Boolean)
    external fun convertCs16(input: ByteBuffer, output: ByteBuffer, count: Int)
    external fun analyze(buffer: ByteBuffer, bins: FloatArray, measurePrefix: Boolean): Float
}

class MainActivity : ComponentActivity() {
    private val usb by lazy { getSystemService(UsbManager::class.java) }
    private val action by lazy { "$packageName.USB_PERMISSION" }
    private var permissionChanges by mutableIntStateOf(0)
    private var foreground by mutableStateOf(false)
    private var devices by mutableStateOf(listOf<UsbDevice>())
    private var diagnostics by mutableStateOf(mapOf<String, String>())
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
            if (intent.action != action) return
            permissionChanges++
            val device = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            device?.let {
                if (usb.hasPermission(it)) {
                    if (intent.getBooleanExtra("inspect", true)) inspect(it)
                }
                else diagnostics += it.deviceName to "Разрешение не предоставлено"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val filter = IntentFilter().apply {
            addAction(action)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
        refresh()
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xff56e4d3))) { Screen() } }
    }

    override fun onStart() { super.onStart(); foreground = true }
    override fun onStop() { foreground = false; super.onStop() }
    override fun onResume() { super.onResume(); refresh() }
    override fun onDestroy() { unregisterReceiver(receiver); super.onDestroy() }
    private fun refresh() {
        devices = usb.deviceList.values.sortedBy { it.deviceName }
        diagnostics = diagnostics.filterKeys { path -> devices.any { it.deviceName == path } }
    }
    private fun requestUsb(device: UsbDevice, inspect: Boolean) {
        val callback = Intent(action).setPackage(packageName).putExtra("inspect", inspect)
        usb.requestPermission(device, PendingIntent.getBroadcast(
            this, device.deviceId, callback, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    private fun inspect(device: UsbDevice) {
        if (!usb.hasPermission(device)) {
            requestUsb(device, true)
            return
        }
        diagnostics += device.deviceName to "Чтение дескрипторов…"
        Thread {
            val report = runCatching {
                val connection = usb.openDevice(device) ?: error("USB openDevice вернул null")
                try { Native.probe(connection.fileDescriptor) } finally { connection.close() }
            }.getOrElse { it.message ?: "Ошибка диагностики" }
            runOnUiThread {
                if (!isDestroyed && devices.any { it.deviceName == device.deviceName })
                    diagnostics += device.deviceName to report
            }
        }.start()
    }

    @Composable
    private fun Screen() {
        var page by rememberSaveable { mutableIntStateOf(0) }
        var digital by rememberSaveable { mutableStateOf(false) }
        var wide by rememberSaveable { mutableStateOf(false) }
        var fullScreen by rememberSaveable { mutableStateOf(false) }
        val toggle = { fullScreen = !fullScreen }
        androidx.activity.compose.BackHandler(fullScreen) { fullScreen = false }
        DisposableEffect(fullScreen) {
            val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
            if (fullScreen) {
                controller.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(bars)
            } else controller.show(bars)
            onDispose { controller.show(bars) }
        }
        Scaffold { inset ->
            Row(Modifier.fillMaxSize().padding(inset)) {
                if (!fullScreen) NavigationRail {
                    listOf("Видео", "DVR", "Настройки").forEachIndexed { index, title ->
                        NavigationRailItem(
                            selected = page == index, onClick = { page = index },
                            icon = { Text(listOf("▶", "●", "⚙")[index]) },
                            label = { Text(title, maxLines = 1) }
                        )
                    }
                }
                Column(
                    Modifier.weight(1f).fillMaxHeight().then(
                        if (fullScreen) Modifier else Modifier.verticalScroll(rememberScrollState()).padding(12.dp)
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (page == 0 && !fullScreen) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !digital, onClick = { digital = false }, label = { Text("Аналог") })
                            FilterChip(selected = digital, onClick = { digital = true }, label = { Text("HDZero") })
                        }
                    }
                    LiveAnalog(
                        usb, devices.firstOrNull { it.vendorId == 0x2357 && it.productId == 0x0138 },
                        foreground, permissionChanges, { requestUsb(it, false) }, fullScreen && !digital,
                        showVideo = page == 0 && !digital, showDvr = page == 1, wide = wide, toggleFullScreen = toggle
                    )
                    if (page == 0 && digital) HdZeroReplay(foreground, fullScreen, toggle)
                    if (page == 2) {
                        Text("Настройки", style = MaterialTheme.typography.titleLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !wide, onClick = { wide = false }, label = { Text("4:3") })
                            FilterChip(selected = wide, onClick = { wide = true }, label = { Text("16:9") })
                        }
                        devices.forEach { device ->
                            Text("${device.productName ?: "USB"} · %04x:%04x".format(device.vendorId, device.productId))
                            Text(diagnostics[device.deviceName] ?: "Ревизия USB ${device.version}")
                            OutlinedButton(onClick = { inspect(device) }) { Text("Диагностика USB") }
                        }
                    }
                }
            }
        }
    }
}