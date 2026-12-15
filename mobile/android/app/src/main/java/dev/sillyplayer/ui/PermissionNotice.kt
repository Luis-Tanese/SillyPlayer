package dev.sillyplayer.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sillyplayer.data.tr

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PermissionNotice(pickers: Pickers, compact: Boolean = false) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    fun enabled() = NotificationManagerCompat.from(context).areNotificationsEnabled()
    var notifications by remember { mutableStateOf(enabled()) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            attempted = true
            notifications = enabled()
        }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) notifications = enabled()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (compact && notifications) return
    Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 12.dp else 0.dp)) {
        if (!compact) Hint(tr("permissions.notice"))
        FlowRow {
            if (!compact) Action(tr("permissions.chooseAudioFolder"), "folder") { pickers.folder("destination") }
            Action(
                if (notifications) tr("permissions.notificationSettings") else tr("permissions.allowNotifications"),
                "settings",
            ) {
                if (
                    Build.VERSION.SDK_INT >= 33 &&
                        !attempted &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) != PackageManager.PERMISSION_GRANTED
                )
                    request.launch(Manifest.permission.POST_NOTIFICATIONS)
                else
                    context.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    )
            }
        }
        if (!compact)
            Hint(if (notifications) tr("permissions.notificationsEnabled") else tr("permissions.notificationsOff"))
    }
}
