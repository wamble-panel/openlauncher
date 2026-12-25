package com.openlauncher.app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.view.View
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.openlauncher.app.ui.screen.MibSymbols
import com.openlauncher.app.ui.screen.MmiFont
import com.openlauncher.app.ui.screen.pressable
import com.openlauncher.app.util.CarCore
import com.openlauncher.app.util.CarInfoLink
import com.openlauncher.app.util.CarLocation
import com.openlauncher.app.util.TwBridge
import com.openlauncher.app.util.UsbMusic
import com.openlauncher.app.util.UsbVideo
import com.openlauncher.app.util.VideoRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * MMI's own video player for the USB stick and SD card, in place of the unit's Video app.
 * Uses the unit's hardware decoders. The picture is hidden while driving (VideoRules), the
 * sound plays on; it stops for calls and for the reverse camera.
 */
class MmiVideoActivity : ComponentActivity() {
    private var videos by mutableStateOf<List<UsbVideo.Video>?>(null)
    private var index by mutableStateOf(-1)
    private var playing by mutableStateOf(false)
    private var hidden by mutableStateOf(false)
    private var problem by mutableStateOf<String?>(null)
    private var view: VideoView? = null
    private var position = 0
    private var resumeOnGain = false

    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val focus by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> { resumeOnGain = false; pause() }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { resumeOnGain = playing; pause() }
                    AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnGain) { resumeOnGain = false; play() }
                }
            }.build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            LaunchedEffect(Unit) { videos = withContext(Dispatchers.IO) { UsbVideo.list(this@MmiVideoActivity) } }
            LaunchedEffect(Unit) {
                var paused = false
                while (true) {
                    hidden = VideoRules.hidden(speed(), hidden)
                    // The camera has the screen while reversing.
                    if (TwBridge.reversing.value && playing) { paused = true; pause() }
                    if (!TwBridge.reversing.value && paused) { paused = false; play() }
                    delay(500)
                }
            }
            BackHandler { if (index >= 0) close() else finish() }
            MmiScale { Box(Modifier.fillMaxSize().background(Color.Black)) { if (index >= 0) Player() else Library() } }
        }
    }

    /** The car's own speed first, the satellites' otherwise. */
    private fun speed(): Int? {
        val gps = CarLocation.get(this).location.value?.speedMps?.let { (it * 3.6f).toInt() }
        val car = CarInfoLink.info.value.speedKmh ?: CarCore.data.value.speedKmh
        return if (car == null) gps else maxOf(car, gps ?: 0)
    }

    override fun onStart() { super.onStart(); CarInfoLink.stream(true) }

    override fun onStop() {
        pause()
        CarInfoLink.stream(false)
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { view?.stopPlayback() }
        audio.abandonAudioFocusRequest(focus)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
    }

    private fun play() {
        if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return
        UsbMusic.pause()
        CarCore.setAux(false)
        // The speakers to the film, as the original player asks at every start.
        CarCore.write(40465, 192, 9)
        view?.start()
        playing = true
    }

    private fun pause() {
        view?.let { v -> if (playing) position = v.currentPosition; if (v.canPause()) v.pause() }
        playing = false
    }

    private fun open(i: Int) {
        val v = videos?.getOrNull(i) ?: return
        problem = null
        position = 0
        index = i
        view?.setVideoURI(v.uri)
        play()
    }

    private fun close() {
        pause()
        view?.stopPlayback()
        view = null
        index = -1
    }

    @Composable
    private fun Player() {
        val video = videos?.getOrNull(index) ?: return
        var controls by remember { mutableStateOf(true) }
        var touched by remember { mutableStateOf(0) }
        var at by remember { mutableStateOf(0f) }
        var length by remember { mutableStateOf(0f) }
        var dragging by remember { mutableStateOf(false) }
        LaunchedEffect(touched, playing) { if (playing) { delay(5000); controls = false } }
        LaunchedEffect(Unit) {
            while (true) {
                view?.let { if (!dragging) at = it.currentPosition.toFloat(); length = it.duration.coerceAtLeast(0).toFloat() }
                delay(500)
            }
        }
        Box(
            Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { controls = !controls; touched++ },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { c ->
                    VideoView(c).also { v ->
                        view = v
                        // MMI asks for the speakers itself, to stop for calls and start again after.
                        v.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
                        v.setOnPreparedListener { if (position > 0) v.seekTo(position) }
                        v.setOnCompletionListener { if (index + 1 < (videos?.size ?: 0)) open(index + 1) else close() }
                        v.setOnErrorListener { _, _, _ -> problem = "This video cannot be played on the unit."; playing = false; true }
                        v.setVideoURI(video.uri)
                        if (playing) v.start()
                    }
                },
            )
            if (hidden) Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Text("The picture comes back when the car stands still. The sound plays on.", color = Color.White, fontFamily = MmiFont, fontSize = 26.sp)
            }
            problem?.let { Text(it, color = Color.White, fontFamily = MmiFont, fontSize = 26.sp) }
            if (controls || problem != null) {
                Row(
                    Modifier.align(Alignment.TopStart).fillMaxWidth().background(Color(0xB0000000)).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Button("arrow_back") { close() }
                    Text(video.title, color = Color.White, fontFamily = MmiFont, fontSize = 26.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(
                    Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0xB0000000)).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Button("skip_previous") { touched++; open((index - 1).coerceAtLeast(0)) }
                    Button(if (playing) "pause" else "play_arrow") { touched++; if (playing) pause() else play() }
                    Button("skip_next") { touched++; if (index + 1 < (videos?.size ?: 0)) open(index + 1) }
                    Text(VideoRules.time(at.toLong()), color = Color.White, fontFamily = MmiFont, fontSize = 22.sp)
                    Slider(
                        value = at.coerceIn(0f, length.coerceAtLeast(1f)), valueRange = 0f..length.coerceAtLeast(1f),
                        onValueChange = { dragging = true; at = it; touched++ },
                        onValueChangeFinished = { view?.seekTo(at.toInt()); dragging = false },
                        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color(0xFF4A4A4A)),
                        modifier = Modifier.weight(1f),
                    )
                    Text(VideoRules.time(length.toLong()), color = Color.White, fontFamily = MmiFont, fontSize = 22.sp)
                }
            }
        }
    }

    @Composable
    private fun Library() {
        Column(Modifier.fillMaxSize().padding(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button("arrow_back") { finish() }
                Text("Video", color = Color.White, fontFamily = MmiFont, fontSize = 34.sp)
            }
            val list = videos
            if (list.isNullOrEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (list == null) "Looking for videos…" else "No videos found on USB or SD card.", color = Color(0xFFA0A0A0), fontFamily = MmiFont, fontSize = 26.sp)
            } else LazyColumn(Modifier.fillMaxSize().padding(top = 12.dp)) {
                itemsIndexed(list) { i, v ->
                    Row(
                        Modifier.fillMaxWidth().height(76.dp).pressable { open(i) }.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        Icon(MibSymbols.get("movie"), null, tint = Color.White, modifier = Modifier.size(32.dp))
                        Column(Modifier.weight(1f)) {
                            Text(v.title, color = Color.White, fontFamily = MmiFont, fontSize = 26.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (v.folder.isNotEmpty()) Text(v.folder, color = Color(0xFFA0A0A0), fontFamily = MmiFont, fontSize = 20.sp, maxLines = 1)
                        }
                        Text(VideoRules.time(v.durationMs), color = Color(0xFFA0A0A0), fontFamily = MmiFont, fontSize = 22.sp)
                    }
                }
            }
        }
    }

    @Composable
    private fun Button(icon: String, onClick: () -> Unit) =
        Box(Modifier.size(72.dp).pressable(onClick), contentAlignment = Alignment.Center) {
            Icon(MibSymbols.get(icon), null, tint = Color.White, modifier = Modifier.size(48.dp))
        }

    companion object {
        fun start(c: Context) = c.startActivity(Intent(c, MmiVideoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
