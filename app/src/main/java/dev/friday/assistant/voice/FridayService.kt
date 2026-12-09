package dev.friday.assistant.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.service.quicksettings.TileService
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import dev.friday.assistant.Assistant
import dev.friday.assistant.MainActivity
import dev.friday.assistant.R
import dev.friday.assistant.Settings
import dev.friday.assistant.inbox.Inbox
import dev.friday.assistant.inbox.InboxDb
import dev.friday.assistant.inbox.InboxVoice
import dev.friday.assistant.inbox.Privacy
import dev.friday.assistant.llm.ChatMessage
import dev.friday.assistant.tools.PhoneTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Hey Friday". A foreground service (Android requires the always-visible notification) that
 * waits for the wake word, then runs one voice conversation: listen, think, act, speak.
 *
 * Only one thing may hold the microphone at a time, so the wake word listener lets go of it
 * for the whole conversation and takes it back afterwards.
 */
class FridayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var settings: Settings
    private lateinit var wake: WakeWord
    private lateinit var speaker: Speaker
    private lateinit var listener: Listener
    private lateinit var acks: AckPlayer
    private var wakeLock: PowerManager.WakeLock? = null

    private var busy = false   // a conversation is in progress
    private var paused = false // the app's own mic button or voice is using the microphone
    private var announceRequested = false // an important message arrived while Friday was busy

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        wake = WakeWord(this)
        speaker = Speaker(this, settings)
        listener = Listener(this, settings)
        acks = AckPlayer(this, settings)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Hey Friday", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Dikhata hai ki Friday wake word sun raha hai"
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!settings.master && intent?.action != ACTION_STOP) {
            // Master off: even a start already in flight must not keep a microphone service alive.
            runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification("OFF"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                settings.voiceWanted = false // the user asked for it to stop, so do not bring it back by itself
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SLEEP_TOGGLE -> {
                // One tap on the notification: no wake phrase to get right.
                settings.asleep = !settings.asleep
                autoSlept = false
                VoiceLog.add(this, if (settings.asleep) "So gayi (notification se)" else "Jaag gayi (notification se)")
                update(if (settings.asleep) "So rahi hu: 'Friday wake up' bolo" else "'Friday' bolo")
                if (running && !busy && !paused) { wake.pause(); wake.resume() }
                return START_STICKY
            }
            ACTION_SPEAK -> {
                val text = intent.getStringExtra("text").orEmpty()
                if (running && text.isNotBlank() && !busy) {
                    session {
                        VoiceState.mode.value = Mode.SPEAKING
                        speaker.speak(text)
                    }
                }
                return START_STICKY
            }
            ACTION_REPLY -> {
                val id = intent.getLongExtra("id", 0L)
                val event = if (id > 0) InboxDb.get(this).event(id) else null
                if (running && event != null && !busy) {
                    session {
                        Inbox.lastEventId = event.id
                        val prompts = VoicePrompts(this, listener, speaker, english = true)
                        val body = prompts.ask("What should I say to ${event.sender}?")?.trim().orEmpty()
                        VoiceState.mode.value = Mode.SPEAKING
                        speaker.speak(if (body.isEmpty()) "Okay, I have not sent anything." else Inbox.confirmAndSend(this, event, body, prompts, english = true))
                    }
                }
                return START_STICKY
            }
            ACTION_CALL -> {
                val who = intent.getStringExtra("who").orEmpty()
                if (running && who.isNotBlank() && !busy) {
                    session {
                        VoiceLog.add(this, "Call aa raha hai: $who")
                        VoiceState.mode.value = Mode.SPEAKING
                        speaker.speak("$who is calling.")
                    }
                }
                return START_STICKY
            }
            ACTION_ANNOUNCE -> {
                if (!running) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                announceRequested = true
                main.post { drainAnnouncements() }
                return START_STICKY
            }
            ACTION_PAUSE, ACTION_RESUME -> {
                if (!running) { // nothing to pause: this call only just started the service
                    stopSelf()
                    return START_NOT_STICKY
                }
                paused = intent?.action == ACTION_PAUSE
                if (paused) wake.pause() else if (!busy) wake.resume()
                return START_STICKY
            }
        }

        if (intent == null) VoiceLog.add(this, "System ne service dobara shuru ki (pehle band ho gayi thi)")
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification("Shuru ho raha hai..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: Exception) {
            // Android only lets a microphone service start while the app is on screen.
            VoiceLog.add(this, "Service start nahi hui: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            main.removeCallbacks(quietTick)
            main.postDelayed(quietTick, 3_000)
            running = true
            refreshTile()
            // Without this the processor may sleep with the screen off and stop hearing the wake word.
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "friday:listening").apply { acquire() }
        }
        val problem = wake.start(
            onWake = { main.post { onWake() } },
            onProblem = { reason ->
                main.post {
                    VoiceLog.add(this, "Wake word band: $reason")
                    update("Band ho gaya: $reason")
                    stopSelf()
                }
            },
        )
        if (problem != null) {
            VoiceLog.add(this, "Wake word start nahi hua: $problem")
            update("Chalu nahi hua: $problem")
            stopSelf()
            return START_NOT_STICKY
        }
        scope.launch { acks.prepare() } // record the spoken answers now, so they can play at once later
        VoiceLog.add(this, if (settings.asleep) "So rahi hu ('Friday wake up' bolo)" else "Sun rahi hu ('Friday' bolo)")
        update(if (settings.asleep) "So rahi hu: 'Friday wake up' bolo" else "'Friday' bolo")
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Android keeps a foreground service alive when the app is swiped away, but some phones do not.
        // If the log stops after this line, the phone killed it.
        VoiceLog.add(this, "App recents se hata di gayi")
        super.onTaskRemoved(rootIntent)
    }

    /** Asks the notification shade tile to redraw itself, so it shows whether listening is on. */
    private fun refreshTile() {
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, FridayTileService::class.java))
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(quietTick)
        running = false
        refreshTile()
        scope.cancel()
        wake.release()
        speaker.shutdown()
        acks.shutdown()
        listener.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        VoiceLog.add(this, "Service band")
        super.onDestroy()
    }

    // ---- One conversation ---------------------------------------------------

    private var wasQuiet: Boolean? = null
    private var autoSlept = false
    private val quietTick = object : Runnable {
        override fun run() {
            runCatching { checkQuiet() }
            main.postDelayed(this, 60_000)
        }
    }

    private fun minutesOf(t: String): Int? {
        val p = t.trim().split(":")
        val h = p.getOrNull(0)?.toIntOrNull() ?: return null
        val m = p.getOrNull(1)?.toIntOrNull() ?: return null
        return h * 60 + m
    }

    /** Sleeps by herself inside the quiet hours (the office) and wakes when they end, unless the user woke her inside them. */
    private fun checkQuiet() {
        val from = minutesOf(settings.quietFrom)
        val to = minutesOf(settings.quietTo)
        if (from == null || to == null) { wasQuiet = null; return }
        val now = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
        val inside = if (from <= to) now in from until to else now >= from || now < to
        if (wasQuiet == inside) return
        wasQuiet = inside
        if (inside && !settings.asleep) {
            settings.asleep = true
            autoSlept = true
            VoiceLog.add(this, "Office time shuru: so gayi (${settings.quietFrom} se ${settings.quietTo})")
            update("So rahi hu: 'Friday wake up' bolo")
            if (!busy && !paused) { wake.pause(); wake.resume() } // the sleeping grammar is read when listening starts
        } else if (!inside && autoSlept) {
            autoSlept = false
            if (settings.asleep) {
                settings.asleep = false
                VoiceLog.add(this, "Office time khatam: jaag gayi")
                update("'Friday' bolo")
                if (!busy && !paused) { wake.pause(); wake.resume() }
            }
        }
    }

    private fun onWake() {
        if (busy || paused) return
        val said = wake.lastHeard.split(" ")
        if (settings.asleep && said.any { it in setOf("call", "message", "whatsapp") } && said.none { it in setOf("wake", "wakeup", "get", "on", "online", "there") }) {
            // Asleep, but a call or a message is still one command away: do it, and go on sleeping.
            session { converse() }
            return
        }
        if (settings.asleep) {
            settings.asleep = false
            update("'Friday' bolo")
            session {
                VoiceLog.add(this, "Jaag gayi (Friday wake up)")
                VoiceState.mode.value = Mode.SPEAKING
                speaker.speak("I'm awake, boss.")
            }
            return
        }
        session { converse() }
    }

    /** Reads out what is waiting, if anything, once Friday is free. */
    private fun drainAnnouncements() {
        if (busy || paused) return
        if (!announceRequested && !settings.driveMode) return
        if (Inbox.nextToAnnounce(this) == null) {
            announceRequested = false
            return
        }
        session { announceLoop() }
    }

    /**
     * One stretch of Friday using the microphone and speaker: the wake word listener lets go of the microphone,
     * music steps aside, [block] runs, and everything goes back. Only one session runs at a time.
     */
    private fun session(block: suspend () -> Unit) {
        busy = true
        talking = true
        scope.launch {
            val audio = getSystemService(AudioManager::class.java)
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                ).build()
            try {
                wake.pause()
                audio.requestAudioFocus(focus) // pauses music so it does not drown out the user
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                VoiceLog.add(this@FridayService, "Gadbad: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                audio.abandonAudioFocusRequest(focus)
                busy = false
                talking = false
                VoiceState.mode.value = Mode.IDLE
                VoiceState.level.value = 0f
                if (!paused) wake.resume()
                update("Bolo")
                drainAnnouncements() // anything important that arrived meanwhile
            }
        }
    }

    /** Reads each waiting message out, then listens a few seconds for what the user wants done with it. */
    private suspend fun announceLoop() {
        val prompts = VoicePrompts(this, listener, speaker, english = true)
        while (settings.driveMode || announceRequested) {
            announceRequested = false
            val event = Inbox.nextToAnnounce(this) ?: break
            Inbox.markAnnounced(this, event.id)
            Inbox.lastEventId = event.id
            VoiceLog.add(this, "Padh rahi hu: ${event.app} ${event.sender} (${(System.currentTimeMillis() - event.ts) / 60000} min purana)")
            update("Bol rahi hu...")
            VoiceState.mode.value = Mode.SPEAKING
            speaker.speak(Inbox.line(event, Privacy.mayReadContent(this)))
            update("Sun rahi hu...")
            VoiceState.mode.value = Mode.LISTENING
            delay(150)
            val said = withTimeoutOrNull(6_000) { listener.listen() }
            VoiceState.mode.value = Mode.THINKING
            VoiceLog.add(this, "Jawab: ${said ?: "-"}")
            if (!InboxVoice.respond(this, event, said, speaker, listener, prompts)) break
        }
    }

    private suspend fun converse() {
        VoiceLog.add(this, "Wake word suna")
        VoiceState.mode.value = Mode.WAKE
        val english = settings.speakEnglish // whether answers stay English; plain tool results always are
        // Friday answers "Yes, boss" while already listening, so a one-breath "Friday, call Gauri" is not lost.
        if (settings.speakAck) {
            scope.launch {
                val ackAt = SystemClock.elapsedRealtime()
                if (acks.play()) VoiceLog.add(this@FridayService, "Jawab diya wake word ka (${since(ackAt)}, parallel)")
            }
        } else {
            scope.launch { chime() }
        }
        val tools = PhoneTools(
            this, settings, VoicePrompts(this, listener, speaker, english = true),
            fromBackground = true, english = true,
        )
        // Kept only while follow-ups last; the conversation ends as soon as Friday does not ask anything.
        val history = mutableListOf<ChatMessage>()

        repeat(MAX_TURNS) { turn ->
            update("Sun rahi hu...")
            VoiceState.mode.value = Mode.LISTENING
            val listenedAt = SystemClock.elapsedRealtime()
            var heard = withTimeoutOrNull(LISTEN_MS) { listener.listen() }
            // The recogniser may catch Friday's own "Yes, boss": drop that and the name, listen again if nothing is left.
            heard = heard?.let(::stripEcho)
            if (heard.isNullOrBlank() && turn == 0) heard = withTimeoutOrNull(LISTEN_MS) { listener.listen() }?.let(::stripEcho)
            if (heard.isNullOrBlank()) {
                // Stay quiet: a false wake in a quiet room should not make Friday talk to itself.
                VoiceLog.add(this, "Kuch suna nahi")
                return
            }
            VoiceLog.add(this, "Suna (${since(listenedAt)}): $heard")
            val spoken = heard.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            if (spoken.size <= 5 && ("sleep" in spoken || ("so" in spoken && ("jao" in spoken || "ja" in spoken)))) {
                settings.asleep = true
                update("So rahi hu: 'Friday wake up' bolo")
                VoiceLog.add(this, "So gayi (Friday go to sleep)")
                VoiceState.mode.value = Mode.SPEAKING
                speaker.speak("Going to sleep. Say Friday wake up when you need me.")
                return
            }
            history += ChatMessage(fromUser = true, text = heard)

            update("Soch rahi hu...")
            VoiceState.mode.value = Mode.THINKING
            val thoughtAt = SystemClock.elapsedRealtime()
            val reply = Assistant.fastReply(heard, tools) ?: Assistant.router(settings).ask(
                Assistant.systemPrompt(spoken = true, english = english, facts = Inbox.facts(this)), history.takeLast(MAX_HISTORY), tools.specs,
            ) { call ->
                tools.run(call).also { VoiceLog.add(this, "Tool ${call.name}: ${it.text}") }
            }
            reply.errors.forEach { VoiceLog.add(this, "Error: $it") }
            VoiceLog.add(this, "Friday (${since(thoughtAt)}, ${reply.provider ?: "koi nahi"}): ${reply.text}")
            update("Bol rahi hu...")
            VoiceState.mode.value = Mode.SPEAKING
            speaker.speak(reply.text)

            history += ChatMessage(fromUser = false, text = reply.text)
            // A question from Friday means an answer is expected, so keep listening without a new wake word.
            if (reply.provider == null || !reply.text.trimEnd().endsWith("?")) return
        }
    }

    private fun stripEcho(text: String): String {
        var t = text.trim()
        val junk = Regex("^(hey\\s+)?friday[,.!?\\s]*|^(yes,?\\s+boss|go ahead|i'?m listening)[,.!?\\s]*", RegexOption.IGNORE_CASE)
        while (true) { val n = junk.replaceFirst(t, ""); if (n == t) break; t = n }
        return t.trim()
    }

    /** Used only when the recorded phrases are not ready, so it speaks one live. */
    private fun acknowledgement(english: Boolean) =
        AckPlayer.ENGLISH.random()

    /** A short beep so it is clear Friday heard its name and is now listening. */
    private suspend fun chime() {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
        tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
        delay(220) // wait out the beep, or it is heard as speech
        tone.release()
    }

    private fun since(startedAt: Long) = "%.1fs".format((SystemClock.elapsedRealtime() - startedAt) / 1000.0)

    // ---- Notification -------------------------------------------------------

    private fun update(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        fun pending(intent: Intent, code: Int) = PendingIntent.getActivity(
            this, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, FridayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Friday")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pending(Intent(this, MainActivity::class.java), 0))
            .addAction(Notification.Action.Builder(null, if (settings.asleep) "Jaago" else "So jao", PendingIntent.getService(
                this, 2, Intent(this, FridayService::class.java).setAction(ACTION_SLEEP_TOGGLE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )).build())
            .addAction(Notification.Action.Builder(null, "Band karo", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "friday_listening"
        private const val NOTIFICATION_ID = 7
        private const val ACTION_STOP = "dev.friday.assistant.STOP"
        private const val ACTION_PAUSE = "dev.friday.assistant.PAUSE"
        private const val ACTION_RESUME = "dev.friday.assistant.RESUME"
        private const val ACTION_ANNOUNCE = "dev.friday.assistant.ANNOUNCE"
        private const val ACTION_CALL = "dev.friday.assistant.CALL"
        private const val ACTION_REPLY = "dev.friday.assistant.REPLY"
        private const val ACTION_SPEAK = "dev.friday.assistant.SPEAK"
        private const val ACTION_SLEEP_TOGGLE = "dev.friday.assistant.SLEEP_TOGGLE"

        /** The tile's tap while Friday is on: sleep or wake, never a full stop, so "Friday call ..." keeps working. */
        fun toggleSleep(context: Context) {
            if (running) context.startService(Intent(context, FridayService::class.java).setAction(ACTION_SLEEP_TOGGLE))
        }

        /** Reads a text out loud (the morning briefing), if Friday is running. */
        fun speak(context: Context, text: String) {
            if (running) context.startService(Intent(context, FridayService::class.java).setAction(ACTION_SPEAK).putExtra("text", text))
        }

        /** The "Reply bolo" button of a message alert: Friday asks what to write and sends it after a yes. */
        fun replyByVoice(context: Context, eventId: Long) {
            if (running) context.startService(Intent(context, FridayService::class.java).setAction(ACTION_REPLY).putExtra("id", eventId))
        }

        /** A call is ringing in drive mode: say who it is. */
        fun announceCall(context: Context, who: String) {
            if (running) context.startService(Intent(context, FridayService::class.java).setAction(ACTION_CALL).putExtra("who", who))
        }

        /** Longest wait for the user to start speaking after the beep. */
        private const val LISTEN_MS = 12_000L
        private const val MAX_TURNS = 4
        private const val MAX_HISTORY = 10

        /** True while Friday is in the middle of a spoken exchange. */
        @Volatile
        var talking = false
            private set

        /** An important message arrived; read it out as soon as Friday is free. */
        fun announce(context: Context) {
            if (running) context.startService(Intent(context, FridayService::class.java).setAction(ACTION_ANNOUNCE))
        }

        /** True while the service is up. Only the main thread reads or writes it. */
        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            if (!Settings(context).master) return
            context.startForegroundService(Intent(context, FridayService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, FridayService::class.java).setAction(ACTION_STOP))
        }

        /** The app's own microphone button and voice need the mic, so wake word listening steps aside. */
        fun pause(context: Context) = signal(context, ACTION_PAUSE)

        fun resume(context: Context) = signal(context, ACTION_RESUME)

        private fun signal(context: Context, action: String) {
            if (running) context.startService(Intent(context, FridayService::class.java).setAction(action))
        }
    }
}
