package com.openlauncher.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openlauncher.app.ui.components.VolumeGestureBox
import com.openlauncher.app.ui.screen.MmiCyan
import com.openlauncher.app.ui.screen.MmiHomeScreen
import com.openlauncher.app.ui.screen.MmiInk
import com.openlauncher.app.ui.screen.MmiIntro
import com.openlauncher.app.ui.screen.MmiPageBg
import com.openlauncher.app.util.CarLocation
import com.openlauncher.app.util.IntroVideo
import com.openlauncher.app.viewmodel.CarViewModel
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private val vm: CarViewModel by viewModels()

    /** Bumped when the Home button is pressed, so the shell returns to the ring menu. */
    private val homeSignal = MutableStateFlow(0)
    // Page asked for by the build machine's screenshot run (adb: --es mmi_page RADIO).
    private val pageRequest = MutableStateFlow<String?>(null)

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        CarLocation.acquire(this, HOLDER)
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // The car's turn knob tunes the radio while the Radio page is open.
        if (com.openlauncher.app.util.KnobTarget.onKey(event)) return true
        // The car's own software turns every knob and wheel-scroll step into a fake
        // next/previous-track key. MMI handles those turns itself, so drop the fake keys.
        if (event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_NEXT || event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (com.openlauncher.app.util.CarCore.knobEcho()) return true
        }
        // Steering-wheel keys reach the foreground app as media keys; send them to
        // whatever is playing instead of letting them fall on the home screen.
        // Only while something is actually playing: a paused USB-music session must not
        // grab the keys meant for Bluetooth music.
        val session = com.openlauncher.app.service.MediaListenerService.nowPlaying.value
        val playingNow = session?.takeIf { it.isPlaying }
        val controls = playingNow?.controller?.transportControls
        val tw = com.openlauncher.app.util.TwBridge
        val down = event.action == android.view.KeyEvent.ACTION_DOWN
        if (controls == null && tw.available && tw.btTrack.value != null) {
            // Bluetooth music on a TS10 unit: steering keys go to the vendor Bluetooth app.
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) tw.btNext(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) tw.btPrev(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_HEADSETHOOK -> { if (down) tw.btToggle(); return true }
            }
        }
        if (controls != null) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) controls.skipToNext(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) controls.skipToPrevious(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_HEADSETHOOK,
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) controls.pause(); return true }
            }
        }
        // Paused (and no Bluetooth track): play/pause resumes the last player instead of doing nothing.
        val paused = session?.controller?.transportControls
        if (paused != null && (event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                event.keyCode == android.view.KeyEvent.KEYCODE_HEADSETHOOK || event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY)) {
            if (down) paused.play()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean =
        com.openlauncher.app.util.KnobTarget.onMotion(event) || super.dispatchGenericMotionEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            // Home with the new MMI switched on: back to the Flutter home.
            if (MmiFlutterActivity.isOn(this)) {
                MmiFlutterActivity.start(this)
                // The classic screens aren't needed behind the new ones: free their memory.
                finish()
                return
            }
            homeSignal.value++
        }
        intent.getStringExtra("flutter_page")?.let { MmiFlutterActivity.start(this, it); return }
        intent.getStringExtra("mmi_page")?.let { pageRequest.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // New MMI (Flutter): open it on top; the classic shell stays underneath for the
        // pages not rebuilt yet. adb: --es flutter_page sound opens a Flutter page directly.
        val flutterPage = intent?.getStringExtra("flutter_page")
        if (flutterPage != null || (MmiFlutterActivity.isOn(this) && intent?.hasExtra("mmi_page") != true)) {
            MmiFlutterActivity.start(this, flutterPage ?: "home")
            splashShown = true // the new screens show their own start-up screen
            // Only a hand-over: don't build the classic screens at all (saves RAM and start-up
            // time on the 2 GB unit). They are built only when a classic page is asked for.
            finish()
            return
        }
        intent?.getStringExtra("mmi_page")?.let { pageRequest.value = it; splashShown = true }
        hideSystemBars()
        requestMissingPermissions()

        setContent { MmiScale {
            val nowPlaying by vm.nowPlaying.collectAsStateWithLifecycle()
            val apps by vm.apps.collectAsStateWithLifecycle()
            val hardwareRadio by vm.hardwareRadio.collectAsStateWithLifecycle()
            val metric by vm.prefs.metric.collectAsStateWithLifecycle()
            val home by homeSignal.collectAsStateWithLifecycle()
            val requested by pageRequest.collectAsStateWithLifecycle()
            // Startup video once per boot (cold start of the app), then the MMI shell.
            var intro by remember { mutableStateOf(!introPlayed && IntroVideo.isSet(this)) }
            if (intro) {
                MmiIntro(IntroVideo.file(this)) {
                    introPlayed = true
                    intro = false
                }
                return@MmiScale
            }
            introPlayed = true
            // Start-up screen (your car + loading line) once per cold start, over the shell.
            var splash by remember { mutableStateOf(!splashShown) }

            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
            VolumeGestureBox(
                accent = MmiCyan,
                panel = MmiPageBg,
                ink = MmiInk,
                modifier = Modifier.background(Color.Black),
            ) {
                MmiHomeScreen(
                    metric = metric,
                    onSetMetric = vm.prefs::setMetric,
                    nowPlaying = nowPlaying,
                    onPlayPause = vm::playPause,
                    onNext = vm::skipNext,
                    onPrev = vm::skipPrev,
                    hardwareRadio = hardwareRadio,
                    radioPackage = vm.prefs.radioPackage,
                    onLaunchRadio = vm::launchHardwareRadioApp,
                    onRadioSeekUp = vm::radioSeekUp,
                    onRadioSeekDown = vm::radioSeekDown,
                    onRadioFm = vm::radioCycleFm,
                    onRadioAm = vm::radioSwitchAm,
                    apps = apps,
                    location = vm.location,
                    bearing = vm.compassBearing,
                    voltage = vm.voltage,
                    onLaunchPackage = vm::launchApp,
                    homeSignal = home,
                    requestPage = requested,
                )
            }
            if (splash) com.openlauncher.app.ui.screen.MmiSplash { splashShown = true; splash = false }
            }
        } }
    }

    private fun requestMissingPermissions() {
        val wanted = com.openlauncher.app.ui.screen.runtimePermissions()
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) permissions.launch(wanted.toTypedArray())
    }

    override fun onStart() {
        super.onStart()
        CarLocation.acquire(this, HOLDER)
    }

    override fun onResume() {
        super.onResume()
        com.openlauncher.app.util.CarCore.screensInFront = true
        vm.refreshMedia()
        // Back from the reverse camera (or another app that took the audio): if music
        // was playing when MMI went to the background, carry on playing.
        val wasPlaying = playingWhenPaused
        val away = android.os.SystemClock.elapsedRealtime() - pausedAt
        playingWhenPaused = false
        // TS10 units report reverse gear themselves (TwBridge resumes after it); this covers the rest.
        if (wasPlaying && away < 3 * 60_000L && !com.openlauncher.app.util.TwBridge.available) {
            window.decorView.postDelayed({
                if (vm.nowPlaying.value?.isPlaying != true) resumeMusic()
            }, 1500)
        }
    }

    override fun onPause() {
        // (The new screens set it again when they come to the front over this one.)
        com.openlauncher.app.util.CarCore.screensInFront = false
        playingWhenPaused = vm.nowPlaying.value?.isPlaying == true
        pausedAt = android.os.SystemClock.elapsedRealtime()
        // Leaving this screen (new MMI, another app) must not leave the knob tuning the radio.
        com.openlauncher.app.util.KnobTarget.radio = false
        super.onPause()
    }

    private fun resumeMusic() {
        val controller = vm.nowPlaying.value?.controller
        if (controller != null) {
            controller.transportControls.play()
        } else if (com.openlauncher.app.util.TwBridge.available) {
            com.openlauncher.app.util.TwBridge.btPlay()
        } else {
            // Bluetooth music from the vendor app has no session: a play key reaches it.
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP).forEach {
                am.dispatchMediaKeyEvent(android.view.KeyEvent(it, android.view.KeyEvent.KEYCODE_MEDIA_PLAY))
            }
        }
    }

    private var playingWhenPaused = false
    private var pausedAt = 0L

    override fun onDestroy() {
        com.openlauncher.app.util.KnobTarget.radio = false
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        CarLocation.release(HOLDER)
    }

    private companion object {
        const val HOLDER = "home"
        var introPlayed = false
        var splashShown = false
    }
}

/** Car codes for the dash knob (5/6) and the side / steering-wheel scroll (19/21). */

/**
 * The classic screens are laid out for 1280 × 800 dp. On any other screen (the 7-inch
 * 1024 × 600 unit, for example) they are scaled to fit, the same rule as the new screens:
 * fit the height, or the width on squarer screens. Uses the panel's real size, so a system
 * bar showing for a moment never changes the scale. Text is not enlarged by the system
 * font size either. On a 1280 × 800 mdpi screen nothing changes.
 */
@androidx.compose.runtime.Composable
private fun MmiScale(content: @androidx.compose.runtime.Composable () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scale = remember(context) {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(m)
        val w = maxOf(m.widthPixels, m.heightPixels).toFloat()
        val h = minOf(m.widthPixels, m.heightPixels).toFloat()
        minOf(w / 1280f, h / 800f)
    }
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(scale, 1f),
        content = content,
    )
}
