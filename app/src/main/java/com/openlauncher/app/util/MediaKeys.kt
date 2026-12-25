package com.openlauncher.app.util

import android.view.KeyEvent
import com.openlauncher.app.service.MediaListenerService

/** Steering-wheel media keys, the same on the new and the classic screens. */
object MediaKeys {
    /** True when the key was used. */
    fun handle(event: KeyEvent): Boolean {
        // Steering-wheel keys reach the foreground app as media keys; send them to
        // whatever is playing instead of letting them fall on the home screen.
        // Only while something is actually playing: a paused USB-music session must not
        // grab the keys meant for Bluetooth music.
        val session = MediaListenerService.nowPlaying.value
        val playingNow = session?.takeIf { it.isPlaying }
        val controls = playingNow?.controller?.transportControls
        val tw = TwBridge
        val down = event.action == KeyEvent.ACTION_DOWN
        // The phone's music through CarPlay / Android Auto, unless something else plays now.
        val link = PhoneLink.status.value
        if (link.audio || (link.hadAudio && playingNow == null && tw.btTrack.value?.playing != true)) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                    if (link.connected) { if (down) PhoneLink.mediaKey(event.keyCode); return true }
            }
        }
        if (controls == null && tw.available && tw.btTrack.value != null) {
            // Bluetooth music on a TS10 unit: steering keys go to the vendor Bluetooth app.
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) tw.btNext(); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) tw.btPrev(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { if (down) tw.btToggle(); return true }
            }
        }
        if (controls != null) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) controls.skipToNext(); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) controls.skipToPrevious(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) controls.pause(); return true }
            }
        }
        // Paused (and no Bluetooth track): play/pause resumes the last player instead of doing nothing.
        val paused = session?.controller?.transportControls
        if (paused != null && (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY)) {
            if (down) paused.play()
            return true
        }
        return false
    }
}
