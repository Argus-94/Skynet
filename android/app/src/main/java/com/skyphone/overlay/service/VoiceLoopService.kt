package com.skyphone.overlay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.skyphone.overlay.AppLog
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.R
import com.skyphone.overlay.ai.VoiceLoop
import com.skyphone.overlay.ai.VoiceLoopSession
import com.skyphone.overlay.ui.AppVoiceSession

/**
 * Foreground service живого голосового цикла (типы microphone|mediaPlayback).
 *
 * Смысл: Android 12+ запрещает доступ к микрофону из фона без foreground
 * service с типом microphone. Пока сервис жив, recognizer и TTS (оба на
 * applicationContext) продолжают работать, когда приложение свёрнуто, чтобы
 * показать экран другому приложению, — пользователь слышит приветствие,
 * результат и следующее слушание поверх чужого экрана. Сервис переживает
 * onPause/onDestroy Activity и останавливается только по явному стопу
 * пользователя или честной остановке цикла по лимиту ошибок распознавания.
 *
 * Старт — только из foreground Activity по действию пользователя и только
 * при выданном RECORD_AUDIO (см. [startIfMicUsable]): фоновый старт
 * microphone FGS запрещён системой, а без разрешения сервис не нужен —
 * разрешение запрашивается из Activity до старта.
 */
class VoiceLoopService : Service() {

    companion object {
        const val ACTION_START = "com.skyphone.overlay.VOICE_LOOP_START"
        const val ACTION_STOP = "com.skyphone.overlay.VOICE_LOOP_STOP"
        private const val CHANNEL_ID = "skyphone_voice_loop"
        private const val NOTIF_ID = 1007

        @Volatile
        var running: Boolean = false
            private set

        /** Стартовать сервис, если цикл включён и микрофон реально доступен. Проверка разрешения/AppOps выполняется внутри — boolean вызывающего не доверяется. */
        fun startIfMicUsable(context: Context, micUsable: Boolean) {
            val loopOn = VoiceLoopSession.isOn()
            val granted = runCatching {
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            val appOp = com.skyphone.overlay.ui.micAppOpStatus(context)
            val actuallyUsable = granted && com.skyphone.overlay.ai.PermissionStatuses.micUsable(micGranted = true, appOp = appOp)
            val effectiveUsable = micUsable && actuallyUsable
            if (!VoiceLoop.shouldRunBackgroundService(loopOn, effectiveUsable)) {
                AppLog.i(
                    AppLog.TAG_VOICE,
                    "Фоновый сервис цикла: старт пропущен (цикл включён=$loopOn, микрофон доступен=$effectiveUsable, granted=$granted, AppOps=$appOp)",
                )
                return
            }
            if (running) {
                AppLog.i(AppLog.TAG_VOICE, "Фоновый сервис цикла: уже запущен — повторный старт пропущен")
                return
            }
            val intent = Intent(context, VoiceLoopService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { failure ->
                    AppLog.e(
                        AppLog.TAG_VOICE,
                        "Фоновый сервис цикла: старт не удался (${failure.javaClass.simpleName}: ${failure.message})",
                        failure,
                    )
                }
        }

        /** Остановить сервис (явный стоп пользователя / остановка цикла по лимиту). */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceLoopService::class.java)) }
                .onFailure { failure ->
                    AppLog.w(AppLog.TAG_VOICE, "Фоновый сервис цикла: стоп не удался (${failure.javaClass.simpleName})")
                }
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Голосовой цикл", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Системный рестарт (intent==null после убийства процесса): поднимаемся,
        // только если цикл всё ещё включён и микрофон реально доступен.
        if (intent == null) {
            val granted = runCatching {
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            val usable = granted && com.skyphone.overlay.ai.PermissionStatuses.micUsable(
                micGranted = true, appOp = com.skyphone.overlay.ui.micAppOpStatus(this),
            )
            if (!VoiceLoop.shouldRunBackgroundService(VoiceLoopSession.isOn(), usable)) {
                AppLog.i(AppLog.TAG_VOICE, "Фоновый сервис цикла: системный рестарт без включённого цикла/микрофона — останавливаюсь")
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        startForeground(NOTIF_ID, buildNotification(), serviceType)
        requestAudioFocus()
        running = true
        AppLog.i(AppLog.TAG_VOICE, "Фоновый сервис голосового цикла запущен: слушание и озвучка продолжатся в фоне")
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.w(AppLog.TAG_VOICE, "Фоновый сервис голосового цикла: системный таймаут FGS — останавливаюсь")
        stopEverything()
        stopSelf(startId)
    }

    /** Единый путь полной остановки: цикл, агент, recognizer/TTS и audio focus. */
    private fun stopEverything() {
        runCatching { com.skyphone.overlay.ui.cancelPhoneAgent() }
        AppVoiceSession.stopLoopExplicitly()
        runCatching { com.skyphone.overlay.ai.TtsSpeaker.shutdown() }
        releaseAudioFocus()
    }

    private var focusRequest: AudioFocusRequest? = null

    private fun requestAudioFocus() {
        runCatching {
            val am = getSystemService(AudioManager::class.java) ?: return
            if (focusRequest == null) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setWillPauseWhenDucked(true)
                    .build()
            }
            val result = am.requestAudioFocus(focusRequest!!)
            AppLog.i(AppLog.TAG_VOICE, "Audio focus живого цикла: запрошен, результат=$result")
        }
    }

    private fun releaseAudioFocus() {
        runCatching {
            val am = getSystemService(AudioManager::class.java) ?: return
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        }
    }

    override fun onDestroy() {
        releaseAudioFocus()
        handler.removeCallbacksAndMessages(null)
        running = false
        AppLog.i(AppLog.TAG_VOICE, "Фоновый сервис голосового цикла остановлен")
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceLoopService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Skynet · живой голосовой цикл включён")
            .setContentText("Слушаю и озвучиваю поверх других приложений. Нажмите «Стоп», чтобы выключить цикл.")
            .setSmallIcon(R.drawable.mark)
            .setOngoing(true)
            .setColor(Color.BLACK)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Стоп", stop).build())
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
