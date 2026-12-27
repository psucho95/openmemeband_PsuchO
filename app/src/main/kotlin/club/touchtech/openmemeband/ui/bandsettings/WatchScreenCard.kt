package club.touchtech.openmemeband.ui.bandsettings

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.screen.WatchScreen
import club.touchtech.openmemeband.screen.WatchScreen.Stage
import club.touchtech.openmemeband.ui.components.PillButton
import club.touchtech.openmemeband.ui.components.PillStyle
import club.touchtech.openmemeband.ui.components.SwitchListRow
import club.touchtech.openmemeband.ui.theme.Omb

/** Yandex Maps itself on the watch: what's missing, start and stop, and how fast the pictures go. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WatchScreenCard(screen: WatchScreen, have: Int?, shipped: Int?, busy: Boolean, onInstall: () -> Unit, resume: Any?) {
    val c = Omb.colors
    val s by screen.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(resume) { screen.refresh() }
    DisposableEffect(Unit) {
        screen.preview = true
        onDispose { screen.preview = false }
    }
    val apps = remember(resume) { screen.apps() }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.surfaceContainer).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.screen_title), style = Omb.text.rowTitle, color = c.text)
        Text(
            stringResource(
                when {
                    apps.isEmpty() -> R.string.screen_no_app
                    s.stage == Stage.NO_SHIZUKU -> R.string.screen_no_shizuku
                    s.stage == Stage.NOT_RUNNING -> R.string.screen_not_running
                    s.stage == Stage.NOT_ALLOWED -> R.string.screen_not_allowed
                    have == null -> R.string.screen_no_map_app
                    s.stage == Stage.STARTING -> R.string.screen_starting
                    s.stage == Stage.RUNNING && s.watching -> R.string.screen_watching
                    s.stage == Stage.RUNNING -> R.string.screen_running
                    s.auto && s.trip -> R.string.screen_trip
                    s.auto -> R.string.screen_auto_ready
                    else -> R.string.screen_ready
                },
            ),
            style = Omb.text.rowSub,
            color = c.textSecondary,
        )
        s.error?.let { Text(stringResource(R.string.screen_error, it), style = Omb.text.meta, color = c.primary) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (s.stage) {
                Stage.NO_SHIZUKU -> Unit
                Stage.NOT_RUNNING -> PillButton(stringResource(R.string.screen_open_shizuku), {
                    context.packageManager.getLaunchIntentForPackage(WatchScreen.SHIZUKU)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                })
                Stage.NOT_ALLOWED -> PillButton(stringResource(R.string.alerts_allow), screen::allow)
                // With the switch on, pictures are only taken on a trip.
                Stage.READY -> if (have != null && (!s.auto || s.trip)) PillButton(stringResource(R.string.screen_start), screen::startNow, enabled = apps.isNotEmpty())
                Stage.STARTING, Stage.RUNNING -> PillButton(stringResource(R.string.screen_stop), screen::stopNow)
            }
        }
        if (shipped != null && (have ?: 0) < shipped) {
            PillButton(stringResource(if (have == null) R.string.screen_install else R.string.screen_update), onInstall, enabled = !busy)
        }
        Text(stringResource(R.string.screen_on_trip), style = Omb.text.rowSub, color = c.text)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(stringResource(R.string.screen_mode_steps), { screen.auto(false) }, style = if (s.auto) PillStyle.TONAL else PillStyle.FILLED)
            PillButton(stringResource(R.string.screen_mode_map), { screen.auto(true) }, style = if (s.auto) PillStyle.FILLED else PillStyle.TONAL)
        }
        Text(stringResource(if (s.auto) R.string.screen_auto_sub else R.string.screen_steps_sub), style = Omb.text.meta, color = c.textSecondary)
        SwitchListRow(stringResource(R.string.screen_pan), checked = s.pan) { on -> screen.pan(on) }
        if (s.stage == Stage.READY || s.stage == Stage.RUNNING) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val sizes = listOf(R.string.screen_small, R.string.screen_medium, R.string.screen_large)
                WatchScreen.DENSITIES.forEachIndexed { i, dpi ->
                    PillButton(stringResource(sizes[i]), { screen.density(dpi) }, style = if (dpi == s.density) PillStyle.FILLED else PillStyle.TONAL)
                }
                if (apps.size > 1) {
                    apps.forEach { app ->
                        val name = if (app.endsWith("yandexnavi")) R.string.screen_app_navigator else R.string.screen_app_maps
                        PillButton(stringResource(name), { screen.choose(app) }, style = if (app == s.app) PillStyle.FILLED else PillStyle.TONAL)
                    }
                }
            }
        }
        if (s.stage == Stage.RUNNING) {
            Text(stringResource(R.string.screen_panel, s.below), style = Omb.text.rowSub, color = c.text)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(stringResource(R.string.screen_panel_fold), screen::fold, style = PillStyle.TONAL)
                PillButton(stringResource(R.string.screen_panel_hide), { screen.below(WatchScreen.BELOW_STEP) }, style = PillStyle.TONAL)
                PillButton(stringResource(R.string.screen_panel_show), { screen.below(-WatchScreen.BELOW_STEP) }, style = PillStyle.TONAL)
            }
        }
        val picture = remember(s.picture) { s.picture?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
        if (picture != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Image(picture, null, Modifier.width(168.dp).height(200.dp).clip(RoundedCornerShape(38.dp)), contentScale = ContentScale.FillBounds)
                if (s.pictures + s.lost > 0) {
                    Text(
                        stringResource(R.string.screen_stats, s.perSecond, s.bytes / 1024f, s.transferMs.toInt(), s.showMs.toInt(), s.lost),
                        style = Omb.text.meta,
                        color = c.textSecondary,
                    )
                }
            }
        }
    }
}
