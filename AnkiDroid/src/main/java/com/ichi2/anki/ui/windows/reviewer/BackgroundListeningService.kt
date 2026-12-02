// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import com.ichi2.anki.R
import com.ichi2.anki.ui.windows.reviewer.BackgroundListening.Command
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

/**
 * Keeps auto advance of the study screen running while the screen is off or the app is in the background,
 * as long as 'Continue auto advance in the background' is enabled and auto advance is on.
 *
 * Without it, the app is frozen or killed in the background, and the CPU sleeps between the media,
 * so the auto advance countdown stops.
 *
 * It holds a partial wake lock, and shows a media notification with the card that is studied,
 * and actions to pause, resume, skip and stop. The card is also sent to Bluetooth devices, like car displays.
 *
 * While it runs, it also sends [Command]s to the study screen:
 * * media buttons, like the ones of a headset, pause, resume and skip, through a [MediaSession]
 * * a call pauses the study session, and it resumes after the call
 * * unplugging the headphones pauses it
 *
 * Started and stopped by [ReviewerFragment] with [BackgroundListening].
 */
class BackgroundListeningService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Whether the service was started to run in the foreground, and not only to handle a notification action */
    private var isRunning = false

    private var mediaSession: MediaSession? = null

    @VisibleForTesting
    val sessionCallback =
        object : MediaSession.Callback() {
            override fun onPlay() = BackgroundListening.send(Command.RESUME)

            override fun onPause() = BackgroundListening.send(Command.PAUSE)

            override fun onSkipToNext() = BackgroundListening.send(Command.NEXT)

            override fun onSkipToPrevious() = BackgroundListening.send(Command.PREVIOUS)

            override fun onStop() = BackgroundListening.send(Command.STOP)

            override fun onCustomAction(
                action: String,
                extras: Bundle?,
            ) {
                if (action == ACTION_STOP) BackgroundListening.send(Command.STOP)
            }
        }

    private var audioModeListener: AudioManager.OnModeChangedListener? = null

    /** Whether the audio mode isn't [AudioManager.MODE_NORMAL], like during a call */
    private var isInterrupted = false
    private var interruptionEndJob: Job? = null

    /** The audio is about to be played by the speaker, like after unplugging the headphones */
    private val becomingNoisyReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
                Timber.i("background listening: audio becoming noisy")
                BackgroundListening.send(Command.PAUSE)
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // the actions of the notification use startService(), not startForegroundService()
        val command =
            when (intent?.action) {
                ACTION_STOP -> Command.STOP
                ACTION_PAUSE -> Command.PAUSE
                ACTION_RESUME -> Command.RESUME
                ACTION_NEXT -> Command.NEXT
                ACTION_PREVIOUS -> Command.PREVIOUS
                else -> null
            }
        if (command != null) {
            Timber.i("background listening: %s requested from the notification", command)
            BackgroundListening.send(command)
            // only run in the foreground if started for it
            if (command == Command.STOP || !isRunning) stopSelf()
            return START_NOT_STICKY
        }
        if (isRunning) {
            showNotification()
            return START_NOT_STICKY
        }
        isRunning = true
        setupMediaSession()
        showNotification()
        acquireWakeLock()
        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listenToAudioMode()
        }
        scope.launch {
            BackgroundListening.isPaused.collect { isPaused ->
                mediaSession?.setPlaybackState(playbackState(isPaused))
                showNotification()
            }
        }
        scope.launch {
            BackgroundListening.nowPlaying.collect { nowPlaying ->
                mediaSession?.setMetadata(nowPlaying?.toMediaMetadata(artist = getString(R.string.app_name)))
                showNotification()
            }
        }
        return START_NOT_STICKY
    }

    /** Shows or updates the notification of the foreground service */
    private fun showNotification() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            // service types exist since Android 10
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
    }

    /** Media buttons, like the ones of a headset, are sent to the active session of the app that plays audio */
    private fun setupMediaSession() {
        mediaSession =
            MediaSession(this, MEDIA_SESSION_TAG).apply {
                setCallback(sessionCallback)
                setPlaybackState(playbackState(BackgroundListening.isPaused.value))
                isActive = true
            }
    }

    private fun playbackState(isPaused: Boolean): PlaybackState =
        PlaybackState
            .Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS,
            ).setState(
                if (isPaused) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (isPaused) 0F else 1F,
            )
            // since Android 13, the media controls of the system show the actions of the session, not the ones of the notification
            .addCustomAction(
                PlaybackState.CustomAction
                    .Builder(ACTION_STOP, getString(R.string.background_listening_stop), R.drawable.ic_listening_stop)
                    .build(),
            ).build()

    /**
     * Calls, including the ones of other apps, change the audio mode. It doesn't need a permission.
     *
     * Audio focus isn't used to detect them: the WebView and the player of the sound tags
     * request it for each clip, so the service would lose it to the app itself.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun listenToAudioMode() {
        val audioManager = getSystemService<AudioManager>() ?: return
        val listener = AudioManager.OnModeChangedListener { mode -> onAudioModeChanged(mode) }
        audioManager.addOnModeChangedListener(mainExecutor, listener)
        audioModeListener = listener
        // a call may be in progress
        onAudioModeChanged(audioManager.mode)
    }

    @VisibleForTesting
    fun onAudioModeChanged(mode: Int) {
        Timber.i("background listening: audio mode %d", mode)
        interruptionEndJob?.cancel()
        if (mode != AudioManager.MODE_NORMAL) {
            if (isInterrupted) return
            isInterrupted = true
            BackgroundListening.send(Command.INTERRUPTION_BEGAN)
        } else if (isInterrupted) {
            // give the system time to release the audio before the card is played again
            interruptionEndJob =
                scope.launch {
                    delay(INTERRUPTION_END_DELAY)
                    isInterrupted = false
                    BackgroundListening.send(Command.INTERRUPTION_ENDED)
                }
        }
    }

    // auto advance may run for hours; the lock is released when the service is destroyed
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        Timber.i("background listening: acquiring wake lock")
        wakeLock =
            getSystemService<PowerManager>()!!
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
    }

    override fun onDestroy() {
        Timber.i("background listening: service destroyed")
        scope.cancel()
        if (isRunning) {
            unregisterReceiver(becomingNoisyReceiver)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioModeListener?.let { getSystemService<AudioManager>()?.removeOnModeChangedListener(it) }
            audioModeListener = null
        }
        mediaSession?.release()
        mediaSession = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun actionPendingIntent(
        action: String,
        requestCode: Int,
    ) = PendingIntentCompat.getService(
        this,
        requestCode,
        Intent(this, BackgroundListeningService::class.java).setAction(action),
        0,
        false,
    )

    private fun buildNotification(): Notification {
        val isPaused = BackgroundListening.isPaused.value
        val nowPlaying = BackgroundListening.nowPlaying.value
        val notificationManager = NotificationManagerCompat.from(this)
        notificationManager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.background_listening_channel))
                .setShowBadge(false)
                .build(),
        )
        // brings the existing task to the front, like the launcher icon
        val openIntent =
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
        val openPendingIntent =
            openIntent?.let { PendingIntentCompat.getActivity(this, 0, it, 0, false) }
        val defaultTitle =
            if (isPaused) {
                R.string.background_listening_notification_title_paused
            } else {
                R.string.background_listening_notification_title
            }
        val builder =
            NotificationCompat
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_star_notify)
                .setContentTitle(nowPlaying?.title ?: getString(defaultTitle))
                .setContentText(nowPlaying?.deckName ?: getString(R.string.background_listening_notification_text))
                .setContentIntent(openPendingIntent)
                .addAction(
                    R.drawable.ic_listening_previous,
                    getString(R.string.background_listening_previous),
                    actionPendingIntent(ACTION_PREVIOUS, 3),
                ).apply {
                    if (isPaused) {
                        addAction(
                            R.drawable.ic_listening_play,
                            getString(R.string.background_listening_resume),
                            actionPendingIntent(ACTION_RESUME, 1),
                        )
                    } else {
                        addAction(
                            R.drawable.ic_listening_pause,
                            getString(R.string.background_listening_pause),
                            actionPendingIntent(ACTION_PAUSE, 2),
                        )
                    }
                }.addAction(
                    R.drawable.ic_listening_next,
                    getString(R.string.background_listening_next),
                    actionPendingIntent(ACTION_NEXT, 4),
                ).addAction(
                    R.drawable.ic_listening_stop,
                    getString(R.string.background_listening_stop),
                    actionPendingIntent(ACTION_STOP, 0),
                ).setOngoing(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        val notification = builder.build()
        // shown by the system as media controls, with the metadata of the session
        val sessionToken = mediaSession?.sessionToken ?: return notification
        return Notification.Builder
            .recoverBuilder(this, notification)
            .setStyle(
                Notification
                    .MediaStyle()
                    .setMediaSession(sessionToken)
                    // pause or resume, next, stop
                    .setShowActionsInCompactView(1, 2, 3),
            ).build()
    }

    companion object {
        @VisibleForTesting
        const val NOTIFICATION_ID = 0x4c495354 // "LIST"
        private const val CHANNEL_ID = "Background listening"
        private const val WAKE_LOCK_TAG = "AnkiDroid:BackgroundListening"
        private const val MEDIA_SESSION_TAG = "AnkiDroidBackgroundListening"

        @VisibleForTesting
        val INTERRUPTION_END_DELAY = 1500.milliseconds

        @VisibleForTesting
        const val ACTION_STOP = "com.ichi2.anki.action.STOP_BACKGROUND_LISTENING"

        @VisibleForTesting
        const val ACTION_PAUSE = "com.ichi2.anki.action.PAUSE_BACKGROUND_LISTENING"

        @VisibleForTesting
        const val ACTION_RESUME = "com.ichi2.anki.action.RESUME_BACKGROUND_LISTENING"
        private const val ACTION_NEXT = "com.ichi2.anki.action.NEXT_BACKGROUND_LISTENING"
        private const val ACTION_PREVIOUS = "com.ichi2.anki.action.PREVIOUS_BACKGROUND_LISTENING"
    }
}

/**
 * Starts and stops [BackgroundListeningService], and connects it to the study screen:
 * the service sends [commands], and the study screen sets [isPaused].
 */
object BackgroundListening {
    /** Sent by [BackgroundListeningService] to the study screen */
    enum class Command {
        /** Pause until [RESUME]: the user asked for it, with the notification or a media button */
        PAUSE,

        /** Play the current card side again */
        RESUME,

        /** Run the auto advance action of the current card side now */
        NEXT,

        /** Play the current card again, from its question */
        PREVIOUS,

        /** Turn off auto advance */
        STOP,

        /** Something else needs the audio, like a call: pause until [INTERRUPTION_ENDED] */
        INTERRUPTION_BEGAN,

        /** Resume, if it was paused by [INTERRUPTION_BEGAN] */
        INTERRUPTION_ENDED,
    }

    private val _commands = MutableSharedFlow<Command>(extraBufferCapacity = 16)
    val commands: SharedFlow<Command> = _commands.asSharedFlow()

    fun send(command: Command) {
        _commands.tryEmit(command)
    }

    /** Whether the study screen paused auto advance and its media because of a [Command]. Set by the study screen */
    val isPaused = MutableStateFlow(false)

    /**
     * The card that is studied, like the track of a music player. It is shown by the notification,
     * and sent to the devices that display what is playing, like a car.
     *
     * @param title the sort field of the note, as text
     * @param deckName the deck that is studied: the album
     * @param trackNumber position of the card among the ones shown since the study screen was opened, starting at 1
     * @param trackCount the number of cards to study in the deck
     */
    data class NowPlaying(
        val title: String,
        val deckName: String,
        val trackNumber: Int,
        val trackCount: Int,
    ) {
        fun toMediaMetadata(artist: String): MediaMetadata =
            MediaMetadata
                .Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, deckName)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, trackNumber.toLong())
                .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, trackCount.toLong())
                .build()
    }

    /** Set by the study screen, while the service runs */
    val nowPlaying = MutableStateFlow<NowPlaying?>(null)

    /** Must be called while the app is visible: a foreground service can't be started from the background */
    fun start(context: Context) {
        Timber.i("background listening: start")
        try {
            ContextCompat.startForegroundService(context, Intent(context, BackgroundListeningService::class.java))
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: the app isn't visible
            Timber.w(e, "background listening: failed to start the service")
        }
    }

    fun stop(context: Context) {
        context.stopService(Intent(context, BackgroundListeningService::class.java))
    }
}
