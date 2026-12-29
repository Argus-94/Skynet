package com.skyphone.overlay.net

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.service.SignInService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume

class SignIn private constructor(private val context: Context) {
    companion object {
        const val ACTION_RETURN = "com.skyphone.overlay.SIGN_IN_RETURN"
        const val CALLBACK_SCHEME = "skyphone"
        const val CALLBACK_HOST = "auth"

        private var instance: SignIn? = null
        fun get(context: Context): SignIn = instance ?: SignIn(context.applicationContext).also { instance = it }
        fun peek(): SignIn? = instance

        fun isAuthReturn(intent: Intent?): Boolean {
            if (intent == null) return false
            if (intent.action == ACTION_RETURN) return true
            val data = intent.data
            return intent.action == Intent.ACTION_VIEW && data != null &&
                data.scheme == CALLBACK_SCHEME && data.host == CALLBACK_HOST
        }
    }

    private val store = TokenStore.create(context)
    private val prefs = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val refresher = SessionRefresher()
    private var pending: OAuthAttempt? = store.loadPending()
    private var loopback: LoopbackServer? = null
    private var exchangeJob: Job? = null
    private var refreshJob: Job? = null
    private val refreshWaiters = mutableListOf<(RefreshOutcome) -> Unit>()
    private var completed: Boolean = false
    private var completedValue: Boolean = false

    val waiting: Boolean get() = pending != null
    val exchanging: Boolean get() = exchangeJob?.isActive == true
    val refreshing: Boolean get() = refreshJob?.isActive == true
    val loopbackActive: Boolean get() = loopback?.let { !it.isClosed } == true

    var message: String = ""
        private set

    var onResult: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            if (completed && value != null) {
                val result = completedValue
                completed = false
                value(result)
            }
        }

    var onStateChanged: (() -> Unit)? = null

    private fun notifyState() {
        onStateChanged?.invoke()
    }

    private fun currentProxy(): String = prefs.getString("http_proxy", "").orEmpty()

    fun start(activity: Activity, selectAccount: Boolean = false) {
        if (exchanging) return
        closeLoopback()
        SignInService.stop(context)
        completed = false
        val attempt = ChatGptOAuth.newAttempt(selectAccount = selectAccount)
        val persisted = runCatching {
            store.clearPending()
            store.savePending(attempt)
        }.onFailure {
            OverlayLog.e("Не удалось сохранить запрос входа")
        }.isSuccess
        if (!persisted) {
            message = "Нет доступа к системному хранилищу. Проверьте блокировку экрана и повторите"
            notifyState()
            return
        }
        pending = attempt
        message = ""
        runCatching { SignInService.start(context) }.onFailure {
            OverlayLog.w("Не удалось запустить службу входа; продолжаю через локальный адрес и ручную вставку")
        }
        try {
            val server = LoopbackServer(
                expectedState = attempt.state,
                onResult = { result -> mainHandler.post { onLoopbackResult(result) } },
                onTimeout = { mainHandler.post { expirePending() } },
            )
            loopback = server
            server.start()
        } catch (_: IOException) {
            loopback = null
            message = "Локальный порт ${ChatGptOAuth.DEFAULT_PORT} порт занят, переключился на ручную вставку: после авторизации в браузере скопируйте полную ссылку в поле ниже."
        }
        notifyState()
        runCatching {
            val uri = Uri.parse(ChatGptOAuth.buildAuthorizeUrl(attempt))
            val browser = CustomTabsClient.getPackageName(activity, emptyList())
            if (browser != null) {
                runCatching {
                    val tab = CustomTabsIntent.Builder().build()
                    tab.intent.setPackage(browser)
                    tab.launchUrl(activity, uri)
                }.onFailure {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                }
            } else {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            }
        }.onFailure {
            cancel("Не удалось открыть браузер. Установите браузер и повторите")
        }
    }

    fun submitManual(raw: String) {
        if (exchanging) return
        val attempt = pending
        if (attempt == null) {
            message = "Сначала нажмите «Войти через ChatGPT», чтобы начать авторизацию"
            notifyState()
            return
        }
        if (!attempt.isValid(System.currentTimeMillis())) {
            expirePending()
            return
        }
        when (val result = ChatGptOAuth.parseManualCallback(raw, attempt.state)) {
            is CallbackResult.Code -> beginExchange(attempt, result.value)
            is CallbackResult.Error -> finishAttempt(describeError(result))
            is CallbackResult.StateMismatch -> {
                message = "Ошибка проверки обратного вызова: ${result.reason}"
                notifyState()
            }
            is CallbackResult.Invalid -> {
                message = result.reason
                notifyState()
            }
        }
    }

    private fun onLoopbackResult(result: CallbackResult) {
        closeLoopback()
        val attempt = pending ?: return
        if (!attempt.isValid(System.currentTimeMillis())) {
            expirePending()
            return
        }
        when (result) {
            is CallbackResult.Code -> beginExchange(attempt, result.value)
            is CallbackResult.Error -> finishAttempt(describeError(result))
            else -> Unit
        }
    }

    private fun beginExchange(attempt: OAuthAttempt, code: String) {
        closeLoopback()
        pending = null
        runCatching { store.clearPending() }
        message = "Завершаю вход…"
        notifyState()
        val proxy = currentProxy()
        exchangeJob = scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val client = SessionRefresher.authHttpClient(proxy)
                        ChatGptOAuth.exchangeCode(client, attempt, code)
                    }
                }
                ensureActive()
                exchangeJob = null
                SignInService.stop(context)
                val creds = result.getOrNull()
                val saved = creds != null && AuthManager.saveSession(context, creds)
                message = when {
                    saved -> "Выполнен вход в ChatGPT"
                    creds != null -> "Не удалось зашифровать и сохранить учётные данные. Проверьте блокировку экрана и повторите"
                    else -> describeExchangeFailure(result.exceptionOrNull())
                }
                deliverResult(saved)
        }
    }

    private fun describeExchangeFailure(error: Throwable?): String {
        OverlayLog.e("Не удалось завершить вход через браузер (${error?.javaClass?.simpleName ?: "unknown"})")
        return when (error) {
            is OAuthException -> when (error.failure) {
                OAuthFailure.REAUTH_REQUIRED -> "Авторизация недействительна. Войдите снова"
                else -> error.message ?: "Вход не удался. Проверьте сеть и повторите"
            }
            is IllegalArgumentException -> "Некорректный адрес прокси. Проверьте настройки сети"
            else -> "Вход не удался. Проверьте сеть и повторите"
        }
    }

    private fun describeError(result: CallbackResult.Error): String {
        if (result.error == "access_denied") return "Авторизация отменена"
        val detail = result.description
            ?.replace(Regex("[\\p{Cntrl}]"), " ")
            ?.trim()
            ?.take(200)
        val safeError = result.error.take(100)
        return if (detail.isNullOrEmpty()) "Ошибка авторизации: $safeError" else "Ошибка авторизации: $safeError（$detail）"
    }

    private fun deliverResult(success: Boolean) {
        val callback = onResult
        if (callback != null) {
            completed = false
            callback(success)
        } else {
            completedValue = success
            completed = true
        }
        notifyState()
    }

    fun cancel(reason: String = "Вход отменён") {
        completed = false
        exchangeJob?.cancel()
        exchangeJob = null
        closeLoopback()
        SignInService.stop(context)
        pending = null
        runCatching { store.clearPending() }
        message = reason
        notifyState()
    }

    private fun finishAttempt(reason: String) {
        completed = false
        closeLoopback()
        SignInService.stop(context)
        pending = null
        runCatching { store.clearPending() }
        message = reason
        notifyState()
    }

    private fun closeLoopback() {
        loopback?.close()
        loopback = null
    }

    fun expirePending() {
        val attempt = pending
        if (attempt != null && !exchanging && !attempt.isValid(System.currentTimeMillis())) {
            finishAttempt("Запрос входа истёк. Нажмите «Войти через ChatGPT» снова")
        }
    }

    fun onServiceTimeout() {
        expirePending()
    }

    fun onServiceDestroyed() {
        if (pending != null && !exchanging && loopback != null) {
            closeLoopback()
            message = "Фоновое прослушивание обратного вызова остановлено. Если авторизация завершена, скопируйте полную ссылку из адресной строки браузера и вставьте её ниже вручную."
            notifyState()
        }
    }

    fun logout(): Boolean {
        cancel("")
        message = ""
        return AuthManager.clearSession(context)
    }

    suspend fun awaitFreshSession(): RefreshOutcome = suspendCancellableCoroutine { continuation ->
        ensureFreshSession { outcome ->
            if (continuation.isActive) continuation.resume(outcome)
        }
    }

    fun ensureFreshSession(onComplete: (RefreshOutcome) -> Unit) {
        refreshWaiters.add(onComplete)
        if (refreshJob?.isActive == true) return
        val proxy = currentProxy()
        refreshJob = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    refresher.ensureFresh(
                        load = { AuthManager.load(context) },
                        save = { AuthManager.saveSession(context, it) },
                        proxy = proxy,
                    )
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    RefreshOutcome.TransientFailure("Не удалось обновить состояние входа. Повторите позже")
                }
            }
            ensureActive()
            refreshJob = null
            val waiters = refreshWaiters.toList()
            refreshWaiters.clear()
            for (waiter in waiters) waiter(outcome)
            notifyState()
        }
    }
}
