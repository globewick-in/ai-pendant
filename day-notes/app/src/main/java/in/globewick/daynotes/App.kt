package `in`.globewick.daynotes

import android.app.Application

class App : Application() {
    override fun onCreate() { super.onCreate(); Vault.init(this); Store.init(this); Audio.init(this); BoardMic.init(this); MicLog.init(this); Voice.load(); Transcriber.start(this) }
}

/** Live state shown on screen. */
object State {
    @Volatile var recording = false
    @Volatile var waiting = false // on, but the wireless mic is not there and the phone's own mic is not wanted
    @Volatile var active = false // recording or paused
    @Volatile var since = 0L // when the current stretch of recording began (elapsedRealtime)
    @Volatile var recordedMs = 0L // recorded before the last pause
    @Volatile var level = 0f
    @Volatile var speech = false
    @Volatile var source = ""
    @Volatile var recordNote = ""
    @Volatile var engine = ""
    @Volatile var working = "" // progress of the end-of-day summary
    @Volatile var version = 0
}
