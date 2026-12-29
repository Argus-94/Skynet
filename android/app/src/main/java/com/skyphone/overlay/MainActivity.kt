package com.skyphone.overlay

import com.skyphone.overlay.ui.showSky
import com.skyphone.overlay.ui.skyDialogBuilder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import androidx.core.content.edit
import androidx.core.net.toUri
import com.skyphone.overlay.input.ROOT_MODE
import com.skyphone.overlay.input.RootInputConnection
import com.skyphone.overlay.input.RootInputException
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.lsposed.LsposedIntegration
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.FastestAccess
import com.skyphone.overlay.net.RefreshOutcome
import com.skyphone.overlay.net.SignIn
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.*
import com.skyphone.overlay.webrtc.SkydiveRtcClient
import kotlinx.coroutines.*

enum class Page { HOME, GUIDE, SETTINGS, ACCOUNT, NETWORK, TOOLS, LOG, MARKS, AI, ONBOARD }

class MainActivity : Activity() {
    companion object {
        private const val MIC = 204
        private const val CAPTURE = 201
        private const val NOTIFY = 203
    }

    val prefs by lazy { getSharedPreferences("skyphone_prefs", MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fastest = FastestPrompt(this, scope)
    private var receipt: String? = null
    private lateinit var frame: FrameLayout
    private var page = Page.HOME
    internal var dockDialog: android.app.Dialog? = null
    private var replay = false
    private var accountFromHome = false
    val signIn by lazy { SignIn.get(this) }
    var account = Account.MISSING
        private set
    private var cancelled = false
    private var capturing = false
    private var waiting: Step? = null
    private var accessDeadline = 0L
    private var opened = SystemClock.elapsedRealtime()
    private var permissionTime = 0L
    private var promptAt = 0L
    private var launchPending = false
    private var grant: Intent? = null
    private var resumingVoice = false
    private var rendered: Step? = null
    private fun dockState() = OverlayService.instance?.let { Triple(it.overlayVisible, it.overlayLocked, it.speakerSilent) }
    private var renderedDock: Triple<Boolean, Boolean, Boolean>? = null
    private var resumed = false
    // Стек предыдущих страниц: «назад» возвращает именно туда, откуда пришли
    // (например, с логов — на страницу управления телефоном или в Диагностику),
    // а не на захардкоженную страницу. Заполняется в show() при реальной
    // смене страницы; повторные show() той же страницы стек не растят.
    // 0.3.24: стек вынесен в чистый PageStack (тестируется юнит-тестами) и
    // сохраняется в savedInstanceState — раньше после пересоздания активити
    // он был пуст, и системный «назад» уходил по захардкоженным правилам
    // мимо предыдущего шага.
    private val pageStack = com.skyphone.overlay.ai.PageStack()
    // Последний say-текст агента с главного экрана (для TTS-then-listen).
    @Volatile private var lastAgentSay = ""
    // 0.3.25: настоящий OnBackPressedDispatcher (androidx.activity) этого
    // экземпляра. В 0.3.24 единственным обработчиком был голый framework
    // OnBackInvokedCallback с PRIORITY_OVERLAY — на устройстве владельца
    // системный жест/кнопка в него не доходили (уходили в системную
    // predictive-анимацию домой), хотя манифест уже разрешал predictive back
    // (enableOnBackInvokedCallback=true). Диспетчер сам регистрирует свой
    // framework-колбэк (PRIORITY_DEFAULT, API>=33) и гарантирует доставку в
    // handleOnBackPressed. Fallback (нет включённых колбэков — недостижимо,
    // наш включён всегда) = классический framework default, как у
    // ComponentActivity.
    @Suppress("DEPRECATION")
    private val backDispatcher = androidx.activity.OnBackPressedDispatcher {
        super@MainActivity.onBackPressed()
    }

    /** Предыдущая страница для кнопки/жеста «назад» (без мутации стека). */
    internal fun peekPreviousPage(): Page? =
        pageStack.peek()?.let { name -> runCatching { Page.valueOf(name) }.getOrNull() }

    /** Куда ведёт «назад» с текущей страницы: стек или прежние правила. */
    internal fun backTarget(): Page? = com.skyphone.overlay.ai.backTargetFor(
        current = page.name,
        previous = pageStack.peek(),
        accountFromHome = accountFromHome,
        onboarded = prefs.getBoolean("ai_onboarded", false),
    )?.let { name -> runCatching { Page.valueOf(name) }.getOrNull() }
    private val dockPrefs = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // The floating controls can change these while Settings is still open.
        if (resumed && (key == DockStyle.SILENT && page == Page.SETTINGS ||
                key == SessionOverlay.CAPTION_MODE && page == Page.MARKS)) {
            val current = page
            frame.post { if (resumed && page == current && dockDialog == null) show(current) }
        }
    }
    private val status get() = OverlayService.status
    val rootMode get() = prefs.getBoolean(ROOT_MODE, false)
    var checkingRoot = false
        private set
    private val inputReady get() = rootMode || com.skyphone.overlay.ui.isSkyAccessibilityEnabledInSystem(this) || SkyAccessibilityService.instance != null
    fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun step() = OverlayService.changes.value.let {
        nextStep(it.status, account, hasMic(), inputReady, it.muted, cancelled, it.voicePaused)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Единый логгер приложения (0.3.7): запись включена по умолчанию,
        // непойманные исключения падают в буфер и в файл лога.
        AppLog.installCrashHandler { stack ->
            runCatching { LogFileExporter.writeCrashFile(applicationContext, stack) }
        }
        AppLog.i(AppLog.TAG_SYSTEM, "Процесс стартовал, версия ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), запись логов включена")
        AuthManager.migrateNetwork(this)
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        frame = FrameLayout(this).apply {
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(frame)
        page = if (prefs.getBoolean("voice_guided", false)) Page.HOME else Page.GUIDE
        savedInstanceState?.let {
            page = Page.valueOf(it.getString("page")!!)
            cancelled = it.getBoolean("cancelled")
            replay = it.getBoolean("replay")
            accountFromHome = it.getBoolean("accountFromHome")
            // 0.3.24: стек страниц переживает пересоздание активити —
            // «назад» после поворота экрана ведёт на тот же предыдущий шаг.
            pageStack.restore(it.getStringArrayList("pageHistory").orEmpty())
        }
        // Стартовый экран решает startupDestination(): настроенный внешний
        // провайдер (включая Cue/Manus) или локальная модель открывают главный
        // экран с голосовым управлением сразу, без гейта входа через ChatGPT.
        // Мастер показывается, только пока ничего не настроено и он не пройден.
        refreshAccount()
        if (savedInstanceState == null) {
            val vault = com.skyphone.overlay.ai.ApiKeyVault.create(this)
            val cfg = vault.loadConfig()
            val localPath = com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this)
                .getString("local_model_path", null)
            val destination = com.skyphone.overlay.ai.startupDestination(
                aiOnboarded = prefs.getBoolean("ai_onboarded", false),
                chatGptAccountReady = account == Account.READY,
                presetId = cfg?.presetId,
                hasUsableApiKey = cfg?.apiKey?.isNotBlank() == true ||
                    vault.hasApiKey(cfg?.presetId ?: ""),
                hasLocalModel = !localPath.isNullOrBlank() &&
                    java.io.File(localPath).exists(),
            )
            page = when (destination) {
                com.skyphone.overlay.ai.StartupDestination.ONBOARDING -> Page.ONBOARD
                com.skyphone.overlay.ai.StartupDestination.HOME_TEXT_CONTROL,
                com.skyphone.overlay.ai.StartupDestination.HOME_VOICE -> Page.HOME
            }
        } else if (!prefs.getBoolean("ai_onboarded", false) && page == Page.HOME) {
            // Восстановление после пересоздания экрана без сохранённого состояния
            // навигации: мастер не навязываем поверх уже открытого главного экрана.
            page = Page.HOME
        }
        // 0.3.25: системный «назад» — ОДИН единый путь через настоящий
        // OnBackPressedDispatcher (androidx.activity), та же функция back(),
        // что и экранная стрелка BACK. Сырой framework-колбэк 0.3.24 убран:
        // два зарегистрированных обработчика на одно событие = риск двойного
        // шага. Диспетчер сам связывает predictive (framework-колбэк,
        // регистрируется в setOnBackInvokedDispatcher ниже) и классику
        // (Activity.onBackPressed → dispatcher.onBackPressed) и гарантирует
        // handleOnBackPressed включённого колбэка. Колбэк включён всегда на
        // время жизни активити: back() сама решает диалог/шаг/корень.
        backDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { back() }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backDispatcher.setOnBackInvokedDispatcher(onBackInvokedDispatcher)
        }
        refreshAccount()
        show(page)
        if (savedInstanceState == null) handle(intent)
        // Let a local mute tap update its labels in place before checking for a redraw.
        scope.launch(Dispatchers.Main) {
            OverlayService.changes.collect {
                if (resumed && page == Page.HOME && rendered != step()) show(Page.HOME)
                if (resumed && page == Page.SETTINGS && !it.status.active) show(Page.SETTINGS)
            }
        }
        scope.launch {
            LsposedIntegration.service.collect {
                if (resumed && rootMode && page == Page.SETTINGS) show(Page.SETTINGS)
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("replay", replay)
        out.putBoolean("accountFromHome", accountFromHome)
        out.putBoolean("cancelled", cancelled)
        out.putStringArrayList("pageHistory", ArrayList(pageStack.snapshot()))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        fastest.cancel()
        opened = SystemClock.elapsedRealtime()
        handle(intent)
    }

    private fun handle(intent: Intent) {
        launchPending = false
        if (SignIn.isAuthReturn(intent)) {
            intent.data = null
            resumingVoice = false
            waiting = null
            capturing = false
            grant = null
            signIn.expirePending()
            refreshAccount()
            show(if (!signIn.waiting && !signIn.exchanging && account == Account.READY) Page.HOME else Page.ACCOUNT)
            return
        }
        if (status.active || intent.action == Intent.ACTION_VIEW) {
            resumingVoice = false
            waiting = null
            capturing = false
            grant = null
            show(Page.HOME)
        } else if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
            !capturing && waiting == null && prefs.getBoolean("voice_guided", false)) {
            permissionTime = 0
            show(Page.HOME)
            launchPending = step() == Step.READY
        }
    }

    fun refreshAccount() {
        account = resolveAccount(AuthManager.load(this), OverlayService.accountRejected)
    }

    private fun maybeRefreshAccount() {
        val creds = AuthManager.load(this) ?: return
        if (account != Account.READY || !creds.isExpired() || creds.refreshToken.isNullOrBlank() || signIn.refreshing) return
        signIn.ensureFreshSession { outcome ->
            if (outcome is RefreshOutcome.ReauthRequired) {
                OverlayService.markAccountRejected()
                signIn.cancel(outcome.message)
            }
            refreshAccount()
            if (resumed && page in setOf(Page.HOME, Page.ACCOUNT, Page.SETTINGS)) show(page)
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!resumed) return
            if (page == Page.HOME) {
                if (accessDeadline > 0) {
                    if (SystemClock.elapsedRealtime() >= accessDeadline) accessDeadline = 0
                    else if (inputReady) {
                        accessDeadline = 0
                        proceed(step())
                        return
                    }
                }
                val current = step()
                if (current != rendered || renderedDock != dockState()) show(Page.HOME)
            }
            frame.removeCallbacks(this)
            if (page == Page.HOME) frame.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        prefs.registerOnSharedPreferenceChangeListener(dockPrefs)
        if (status.active) OverlayService.instance?.refreshOverlay()
        signIn.onResult = { success ->
            if (success) {
                if (status.active) OverlayService.instance?.stopSession("account_login")
                OverlayService.accountReplaced()
                refreshAccount()
                toast("Выполнен вход в ChatGPT")
                show(Page.HOME)
            } else {
                refreshAccount()
                show(Page.ACCOUNT)
            }
        }
        signIn.onStateChanged = {
            if (resumed) {
                refreshAccount()
                if (page == Page.ACCOUNT || (page == Page.HOME && !signIn.refreshing)) show(page)
            }
        }
        signIn.expirePending()
        refreshAccount()
        // Вернулись из системных настроек спец. возможностей (или Root):
        // статус службы на открытой странице должен обновиться сразу.
        com.skyphone.overlay.ui.refreshAccessibilityStatus()
        if (page == Page.HOME && (signIn.waiting || signIn.exchanging)) show(Page.ACCOUNT)
        else if (page == Page.SETTINGS || page == Page.MARKS || page == Page.ACCOUNT ||
            (page == Page.HOME && status.active)) show(page)
        else if (page == Page.HOME) show(page)
        // Возврат в приложение после показа экрана в другом приложении:
        // включённый живой цикл НЕ выключался в паузе и продолжал работу в
        // foreground service — возобновляем слушание без повторного старта
        // пользователем (обычно это no-op: сервис уже слушает). Заодно
        // страхуем сам сервис: если процесс/сервис были убиты системой,
        // а цикл в памяти включён, поднимаем его снова при доступном микрофоне.
        if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
            val micGrantedResume = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val micUsableResume = micGrantedResume &&
                com.skyphone.overlay.ai.PermissionStatuses.micUsable(
                    micGranted = true,
                    appOp = com.skyphone.overlay.ui.micAppOpStatus(this),
                )
            com.skyphone.overlay.service.VoiceLoopService.startIfMicUsable(this, micUsable = micUsableResume)
            frame.postDelayed({
                if (resumed && com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
                    com.skyphone.overlay.ui.AppVoiceSession.ensure(this@MainActivity)
                    com.skyphone.overlay.ui.AppVoiceSession.restartListeningIfOn()
                }
            }, 300)
        }
        maybeRefreshAccount()
        frame.removeCallbacks(refresh)
        refresh.run()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (page != Page.HOME || status.active) {
            launchPending = false
            resumingVoice = false
            grant = null
            return
        }
        // Some overlay settings screens return without delivering an activity result.
        if (waiting == Step.READY && resumingVoice) {
            endPrompt()
            if (!Settings.canDrawOverlays(this)) toast("Плавающее окно не включено; его можно включить позже в настройках")
        }
        if (waiting == Step.ACCESS || waiting == Step.MIC) {
            resumingVoice = if (waiting == Step.MIC) hasMic() else inputReady
            if (waiting == Step.ACCESS && !resumingVoice) accessDeadline = SystemClock.elapsedRealtime() + 2000
            endPrompt()
        }
        grant?.let { data ->
            grant = null
            val handoffReceipt = receipt
            receipt = null
            if (!hasMic() || !inputReady) return
            runCatching {
                startForegroundService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START_SESSION
                    putExtra(OverlayService.EXTRA_RESULT_CODE, RESULT_OK)
                    putExtra(OverlayService.EXTRA_RESULT_DATA, data)
                    putExtra("opened", opened)
                    putExtra("permissions", permissionTime)
                    putExtra(FastestAccess.RECEIPT, handoffReceipt)
                })
            }.onFailure { toast("Не удалось начать сеанс; проверьте разрешения на микрофон и общий доступ") }
            return
        }
        if (resumingVoice || launchPending) {
            if (launchPending) fastest.beforeAutomaticStart()
            resumingVoice = false
            launchPending = false
            proceed(step())
        }
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(dockPrefs)
        dockDialog?.dismiss()
        signIn.onResult = null
        signIn.onStateChanged = null
        if (fastest.checking) {
            fastest.cancel()
            if (page == Page.HOME) show(Page.HOME)
        }
        accessDeadline = 0
        resumed = false
        frame.removeCallbacks(refresh)
        // Уход в другое приложение / показ экрана телефону: включённый живой
        // цикл НЕ останавливаем, recognizer/TTS НЕ уничтожаем. Слушание и
        // озвучка продолжают работу в foreground service голосового цикла
        // (microphone|mediaPlayback, applicationContext): звук включается и
        // в фоне, поверх другого приложения. Остановка — только явный стоп.
        com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.PAGE_LEFT)
        if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
            AppLog.i(
                AppLog.TAG_VOICE,
                "Приложение свёрнуто: живой цикл продолжит работу в фоне (foreground service), " +
                    "слушание и озвучка не прерываются",
            )
        }
        super.onPause()
    }

    override fun onDestroy() {
        fastest.cancel()
        scope.cancel()
        // Диспетчер «назад» этого экземпляра умирает вместе с ним: его
        // framework-колбэк снимает сам диспетчер (onDestroy диспетчера
        // системы), отдельной отписки не нужно.
        // Экран уничтожен: отписываем UI-колбэки контроллера, чтобы он не
        // держал старые View. Сам включённый цикл и сервис не останавливаем.
        com.skyphone.overlay.ui.AppVoiceSession.detachCallbacks()
        // Уничтожение экрана цикл не выключает: состояние живёт в приложении,
        // пока жив процесс. Остановка — только явный стоп/кнопка или завершение процесса.
        super.onDestroy()
    }

    fun back() {
        // 0.3.25: вход виден в логе всегда — по нему видно, дошло ли событие
        // системного «назад» до приложения (раньше 0.3.24 на устройстве
        // владелец жаловался, что системный назад не срабатывает, а в логе
        // не было ни одной строки: событие либо не доходило, либо уходило
        // в системную predictive-анимацию мимо колбэка).
        AppLog.i(AppLog.TAG_SYSTEM, "Системный «назад»: событие получено, экран=${page.name}, стек=${pageStack.snapshot()}")
        // 0.3.24: единый путь системного «назад» и экранной стрелки BACK —
        // всегда ровно один шаг назад. Порядок (backActionFor):
        // открытый диалог закрывается первым (экран под ним остаётся) →
        // GUIDE завершает знакомство → HOME (корень) сворачивает приложение →
        // предыдущая страница из стека → прежнее правило экрана.
        val action = com.skyphone.overlay.ai.backActionFor(
            current = page.name,
            previous = pageStack.peek(),
            accountFromHome = accountFromHome,
            onboarded = prefs.getBoolean("ai_onboarded", false),
            // E D-01: любой открытый sky-диалог (реестр showSky) ИЛИ dockDialog
            // (DockPreview — обычный Dialog вне showSky) закрывается первым.
            dialogOpen = dockDialog?.isShowing == true ||
                com.skyphone.overlay.ui.ActiveSkyDialogs.topShowing() != null,
        )
        when (action) {
            com.skyphone.overlay.ai.BackAction.DismissDialog -> {
                // Верхний диалог реестра приоритетнее: dockDialog-DockEditor
                // сам зарегистрирован через showSky и тоже в реестре.
                val top = com.skyphone.overlay.ui.ActiveSkyDialogs.topShowing()
                if (top != null && top !== dockDialog) top.dismiss() else dockDialog?.dismiss()
                AppLog.i(AppLog.TAG_SYSTEM, "Системный «назад»: закрыт открытый диалог, экран «${page.name}» остался")
            }
            is com.skyphone.overlay.ai.BackAction.Navigate -> {
                val target = runCatching { Page.valueOf(action.target) }.getOrNull() ?: return
                // Снимаем запись, на которую возвращаемся, чтобы повторный
                // «назад» не зациклился на той же странице.
                pageStack.removeTop(target.name)
                if (page == Page.ACCOUNT && (signIn.waiting || signIn.exchanging)) signIn.cancel()
                suppressHistoryPush = true
                show(target)
            }
            is com.skyphone.overlay.ai.BackAction.Show -> {
                val target = runCatching { Page.valueOf(action.target) }.getOrNull() ?: return
                if (page == Page.ACCOUNT && (signIn.waiting || signIn.exchanging)) signIn.cancel()
                suppressHistoryPush = true
                show(target)
            }
            com.skyphone.overlay.ai.BackAction.FinishGuide -> finishGuide()
            com.skyphone.overlay.ai.BackAction.MoveTaskToBack -> {
                cancelled = false
                waiting = null
                moveTaskToBack(true)
            }
        }
    }

    /**
     * 0.3.25: классический путь системного «назад». В 0.3.24 единственный
     * обработчик был сырой predictive-колбэк OnBackInvokedCallback
     * (MainActivity.kt:180-184): на устройстве владельца жест/кнопка уходили
     * в системную predictive-анимацию домой мимо него (манифест
     * enableOnBackInvokedCallback=true уже стоял, колбэк снимался только в
     * onDestroy — то есть ломалась именно доставка события в голый
     * framework-колбэк без OnBackPressedDispatcher). Теперь событие идёт
     * ОДНИМ путём в функцию [back]: predictive-жест — framework-колбэк
     * диспетчера → dispatcher.onBackPressed → handleOnBackPressed; кнопка —
     * этот onBackPressed → dispatcher.onBackPressed → handleOnBackPressed.
     * Тот же ComponentActivity так и делает (его onBackPressed =
     * onBackPressedDispatcher.onBackPressed()). Сырой overlay-колбэк убран,
     * чтобы не было двойного шага. Fallback диспетчера (нет включённых
     * колбэков) зовёт super.onBackPressed() — стандартное поведение.
     */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        backDispatcher.onBackPressed()
    }

    fun startGuide() {
        replay = true
        show(Page.GUIDE)
    }

    private fun finishGuide() {
        prefs.edit().putBoolean("voice_guided", true).apply()
        show(if (replay) Page.SETTINGS else Page.HOME)
    }

    // true на время перехода по «назад»: покинутую страницу в стек не добавляем,
    // иначе стек зацикливает возврат (HOME→SETTINGS→AI→назад→SETTINGS→назад→AI).
    private var suppressHistoryPush = false

    fun show(target: Page) {
        // Уход со страницы цикл НЕ останавливает (как в оригинале: сессия
        // живёт поверх других экранов и приложений). Внутренняя навигация
        // между своими экранами слушание НЕ отменяет и НЕ перезапускает:
        // VoiceLoopSession сохраняется, активное слушание продолжается на
        // новом экране. Уход в фон (onPause) слушание тоже не отменяет:
        // recognizer и TTS живут в foreground service на applicationContext.
        com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.PAGE_LEFT)
        val keepY = if (target == page && target in setOf(Page.MARKS, Page.SETTINGS, Page.TOOLS, Page.AI, Page.ONBOARD)) {
            (frame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        } else 0
        if (target != Page.HOME) fastest.cancel()
        if (target == Page.ACCOUNT) accountFromHome = page == Page.HOME || page == Page.ACCOUNT && accountFromHome
        // Запоминаем предыдущую страницу только при реальной смене экрана:
        // перерендеры той же страницы и возврат по «назад» стек не плодят.
        pageStack.pushPrevious(page.name, target.name, suppressHistoryPush)
        suppressHistoryPush = false
        if (target != page) window.insetsController?.hide(WindowInsets.Type.ime())
        page = target
        frame.removeCallbacks(refresh)
        if (resumed && page == Page.HOME) frame.postDelayed(refresh, 500)
        // Защита окна от снимков не устанавливается: скриншоты и запись экрана приложения разрешены.
        val content = when (target) {
            Page.HOME -> home()
            Page.GUIDE -> guide({
                replay = false
                finishGuide()
                beginVoice()
            }, ::finishGuide)
            Page.AI -> aiProvidersPage()
            Page.ONBOARD -> onboardingPage()
            Page.LOG -> logsPage()
            else -> settingsPage(target)
        }
        val margin = if (resources.configuration.screenWidthDp < 360) 16 else 24
        content.setPadding(dp(margin), dp(10), dp(margin), dp(28))
        // Экран логов содержит собственный внутренний ScrollView с
        // weight=1f (текст занимает остаток высоты). Внешний fillViewport
        // ScrollView поверх него ломал этот weight (скролл схлопывался,
        // экран уезжал вниз). Поэтому для Page.LOG контент кладётся
        // напрямую с явной высотой; остальные страницы — как раньше.
        if (target == Page.LOG) {
            frame.removeAllViews()
            frame.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER).apply {
                if (resources.configuration.screenWidthDp > 520) width = dp(520)
            })
            content.alpha = .55f
            content.animate().alpha(1f).setDuration(160).start()
        } else {
            val scroller = ScrollView(this).apply {
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                addView(content)
            }
            frame.removeAllViews()
            frame.addView(scroller, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER).apply {
                val limit = if (wide && page == Page.HOME) 780 else 520
                if (resources.configuration.screenWidthDp > limit) width = dp(limit)
            })
            if (keepY > 0) scroller.post { scroller.scrollTo(0, keepY) }
            else {
                scroller.alpha = .55f
                scroller.animate().alpha(1f).setDuration(160).start()
            }
        }
        // Навигация между своими экранами слушание НЕ перезапускает: если
        // контроллер уже слушает (LISTENING), новый startListening не нужен —
        // раньше именно отсюда прилетали двойные запуски подряд (ошибка 5 в
        // логе устройства). Слушание возобновляется только там, где оно
        // реально было прервано: возврат в приложение (onResume) и таймеры
        // после ошибок/TTS. restartListeningIfOn() дополнительно защищён
        // no-op при активном слушании.
    }

    private val wide get() = resources.configuration.screenWidthDp >= 560 &&
        resources.configuration.screenHeightDp < 520

    private fun home() = stack().apply {
        gravity = android.view.Gravity.TOP
        val current = step()
        rendered = current
        renderedDock = dockState()
        val fast = fastest.selected
        // Внешний ИИ-провайдер (включая Cue/Manus) или локальная модель настроены:
        // голосовое управление — главный путь, вход через ChatGPT не нужен.
        val vaultHome = com.skyphone.overlay.ai.ApiKeyVault.create(this@MainActivity)
        val cfgHome = vaultHome.loadConfig()
        val localPathHome = com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this@MainActivity)
            .getString("local_model_path", null)
        val hasLocalHome = !localPathHome.isNullOrBlank() && java.io.File(localPathHome).exists()
        val hasKeyHome = cfgHome?.apiKey?.isNotBlank() == true ||
            vaultHome.hasApiKey(cfgHome?.presetId ?: "")
        val externalReady = com.skyphone.overlay.ai.externalConfigured(
            cfgHome?.presetId, hasKeyHome, hasLocalHome,
        )
        // Режим главного экрана по выбранному провайдеру: внешний/локальная —
        // только управление телефоном; ChatGPT — только его сессия и скорость;
        // ничего не настроено — выбор модели. GPT-контролы при внешнем
        // провайдере не показываются (как в оригинале: один главный сценарий).
        val modeHome = com.skyphone.overlay.ai.homeMode(
            presetId = cfgHome?.presetId,
            hasUsableApiKey = hasKeyHome,
            hasLocalModel = hasLocalHome,
            chatGptAccountReady = account == Account.READY,
        )
        val visHome = com.skyphone.overlay.ai.homeVisibility(modeHome)
        val textControlOnly = externalReady && !status.active
        // Общий голосовой контроллер приложения: тот же живой цикл, что и на
        // странице управления. Создаётся здесь один раз и переживает смену
        // экранов; уход в другие приложения цикл не останавливает.
        val appVoice = com.skyphone.overlay.ui.AppVoiceSession.ensure(this@MainActivity)
        val homeLoopStatus = label(com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state), 15, muted).apply { gravity = Gravity.START }
        val homeVoiceStatus = label("", 15, muted).apply { gravity = Gravity.START }
        com.skyphone.overlay.ui.AppVoiceSession.onState = { state ->
            homeVoiceStatus.text = when (state) {
                com.skyphone.overlay.ai.VoiceInput.MicState.LISTENING -> "Слушаю… скажите задачу телефону"
                com.skyphone.overlay.ai.VoiceInput.MicState.NO_PERMISSION -> "Нужен микрофон: нажмите кнопку ещё раз и разрешите запись звука."
                com.skyphone.overlay.ai.VoiceInput.MicState.UNAVAILABLE -> com.skyphone.overlay.ai.AccessibilityGuide.RECOGNITION_UNAVAILABLE_RU
                com.skyphone.overlay.ai.VoiceInput.MicState.BUSY -> "Модель выполняет задачу…"
                com.skyphone.overlay.ai.VoiceInput.MicState.READY -> ""
            }
            homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
        }
        com.skyphone.overlay.ui.AppVoiceSession.onError = { message ->
            homeVoiceStatus.text = message
            homeVoiceStatus.setTextColor(alert)
            homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
            if (message.contains("Распознавание речи недоступно")) {
                if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
                    com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.RECOGNITION_UNAVAILABLE)
                    homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                }
            } else if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
                com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.LISTEN_ERROR)
                homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - com.skyphone.overlay.ai.VoiceLoopSession.lastErrorShownAtMs > 5000) {
                    com.skyphone.overlay.ai.VoiceLoopSession.lastErrorShownAtMs = now
                    homeVoiceStatus.text = message
                }
                window.decorView.postDelayed({
                    if (com.skyphone.overlay.ai.VoiceLoopSession.state == com.skyphone.overlay.ai.VoiceLoop.State.RESTARTING) {
                        com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.RESTART_TIMER)
                        homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                        if (com.skyphone.overlay.ai.VoiceLoop.State.LISTENING == com.skyphone.overlay.ai.VoiceLoopSession.state) {
                            appVoice.requestPermissionOrListen()
                        }
                    }
                }, com.skyphone.overlay.ai.VoiceLoopSession.restartDelayForError(com.skyphone.overlay.ai.VoiceLoopSession.lastErrorCode))
            }
        }
        // Ошибки распознавания с кодом (13 и др.): счётчики одинаковых ошибок
        // и провалов подряд, экспоненциальный backoff и остановка после
        // лимита — вместо бесконечного круга (по логу устройства код 13
        // повторялся 54 раза, а в 0.3.9 коды чередовались 13→2 и круг не
        // останавливался никогда). Текстовый onError выше остаётся только
        // для недоступности распознавания и прочих некодированных отказов.
        com.skyphone.overlay.ui.AppVoiceSession.onErrorCode = { code, message ->
            homeVoiceStatus.text = message
            homeVoiceStatus.setTextColor(alert)
            homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
            if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
                val stop = com.skyphone.overlay.ai.VoiceLoopSession.noteListenError(code)
                if (stop) {
                    com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.RECOGNITION_UNAVAILABLE)
                    com.skyphone.overlay.service.VoiceLoopService.stop(this@MainActivity)
                    homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                    homeVoiceStatus.text = com.skyphone.overlay.ai.VoiceInput.repeatedErrorStatusRu(code)
                    AppLog.e(
                        AppLog.TAG_VOICE,
                        "Слушание остановлено (главный экран): провалов подряд ${com.skyphone.overlay.ai.VoiceLoopSession.consecutiveFailures} " +
                            "(одинаковых code=$code: ${com.skyphone.overlay.ai.VoiceLoopSession.consecutiveSameErrors}), лимиты " +
                            "${com.skyphone.overlay.ai.VoiceLoop.MAX_CONSECUTIVE_SAME_ERRORS}/${com.skyphone.overlay.ai.VoiceLoop.MAX_CONSECUTIVE_FAILURES}. " +
                            "Дальнейшие рестарты прекращены.",
                    )
                } else {
                    com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.LISTEN_ERROR)
                    homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                    // Простой (6/7) переслушивается почти сразу (300 мс), провалы — по backoff.
                    val delayMs = com.skyphone.overlay.ai.VoiceLoopSession.restartDelayForError(code)
                    window.decorView.postDelayed({
                        if (com.skyphone.overlay.ai.VoiceLoopSession.state == com.skyphone.overlay.ai.VoiceLoop.State.RESTARTING) {
                            com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.RESTART_TIMER)
                            homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                            if (com.skyphone.overlay.ai.VoiceLoopSession.state == com.skyphone.overlay.ai.VoiceLoop.State.LISTENING) {
                                appVoice.requestPermissionOrListen()
                            }
                        }
                    }, delayMs)
                }
            }
        }
        // Свободная фраза с главного экрана сразу уходит агенту выбранного
        // провайдера: голос — единственный путь управления телефоном.
        com.skyphone.overlay.ui.AppVoiceSession.handler = com.skyphone.overlay.ui.VoiceSessionHandler(
            activity = this@MainActivity,
            onFreeTask = { recognized ->
                lastAgentSay = ""
                homeVoiceStatus.text = "Вы сказали: $recognized"
                homeVoiceStatus.setTextColor(muted)
                run {
                    this@MainActivity.startPhoneTaskPublic(
                        task = recognized,
                        onStatus = { msg -> homeVoiceStatus.text = msg },
                        onSay = { msg ->
                            lastAgentSay = msg
                            homeVoiceStatus.text = msg
                        },
                        onFinished = {
                            if (com.skyphone.overlay.ai.VoiceLoopSession.isOn() && !com.skyphone.overlay.ui.isPhoneAgentCancelled()) {
                                com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.AGENT_FINISHED)
                                homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                                // Следующее слушание — только по TTS onDone (или сразу,
                                // если озвучка выключена/пуста): фикс. задержка слушание не стартует.
                                val plainFin = com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this@MainActivity)
                                val toSpeakFin = com.skyphone.overlay.ai.VoiceInput.speechTextForReply(lastAgentSay)
                                val listenAfterTts = {
                                    if (com.skyphone.overlay.ai.VoiceLoopSession.isOn() && com.skyphone.overlay.ai.VoiceLoopSession.state == com.skyphone.overlay.ai.VoiceLoop.State.SPEAKING) {
                                        com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.TTS_DONE)
                                        homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                                        appVoice.requestPermissionOrListen()
                                    }
                                }
                                if (plainFin.getBoolean("voice_auto_speak", true) && toSpeakFin.isNotEmpty()) {
                                    this@MainActivity.speakRussianPublic(toSpeakFin, onDone = listenAfterTts, onError = { listenAfterTts() })
                                } else {
                                    listenAfterTts()
                                }
                            }
                        },
                    )
                }
            },
            onStatus = { msg -> homeVoiceStatus.text = msg },
            onStopLoop = {
                com.skyphone.overlay.ui.AppVoiceSession.stopLoopExplicitly()
                com.skyphone.overlay.ui.cancelPhoneAgent()
                homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
            },
            onOpenPage = { target -> show(target) },
            onOpenAccessibilitySettings = { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            autoSpeak = { com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this@MainActivity).getBoolean("voice_auto_speak", true) },
            speak = { text -> this@MainActivity.speakRussianPublic(text) {} },
            clearLog = { homeVoiceStatus.text = "" },
            toggleSpeak = {
                val plain = com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this@MainActivity)
                val nowOn = !plain.getBoolean("voice_auto_speak", true)
                plain.edit().putBoolean("voice_auto_speak", nowOn).apply()
                homeVoiceStatus.text = if (nowOn) "Озвучка включена." else "Озвучка выключена."
            },
            repeatSpeech = { /* на главном нет поля ответа; текст уже озвучен циклом */ },
            speakReply = { /* см. repeatSpeech */ },
            runTaskFromField = { recognized ->
                homeVoiceStatus.text = "Вы сказали: $recognized"
            },
            confirmYes = { homeVoiceStatus.text = "Подтверждение удаления ключа доступно на странице провайдеров." },
            confirmNo = { homeVoiceStatus.text = "Отменено. Ничего не удалено." },
            checkConnection = { show(Page.AI) },
            downloadModel = { show(Page.AI) },
            saveSettings = { homeVoiceStatus.text = "Настройки сохраняются кнопкой «Сохранить» на странице провайдеров." },
            deleteKeyRequest = {
                homeVoiceStatus.text = com.skyphone.overlay.ai.VoiceCommands.confirmationQuestionRu(com.skyphone.overlay.ai.VoiceCommands.classify("удали ключ"))
                homeVoiceStatus.setTextColor(alert)
            },
            keyManualOnly = {
                homeVoiceStatus.text = com.skyphone.overlay.ai.VoiceCommands.spokenReplyRu(com.skyphone.overlay.ai.VoiceCommands.classify("ключ"))
                homeVoiceStatus.setTextColor(alert)
                show(Page.AI)
            },
        )
        com.skyphone.overlay.ui.AppVoiceSession.onListeningRestart = { appVoice.requestPermissionOrListen() }
        put(stack(false).apply {
            put(label("Skynet", 22, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            // Явный INK: прежний soft (=SURFACE_RAISED #23232B) тинтовал
            // шестерёнку тёмно-серым на чёрном фоне — на скрине владельца
            // 0.3.19 глиф едва различим (фикс подложки 0.3.19 сработал,
            // остался тёмный тинт). Шапочные иконки — всегда яркие.
            put(icon(Glyph.SETTINGS, "Настройки", SkyPalette.INK) { show(Page.SETTINGS) }, w = dp(48), h = dp(48))
        })
        val headingText = if (textControlOnly) "Голосовое управление телефоном" else current.title
        val heading = label(headingText, if (wide) 24 else 30, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isAccessibilityHeading = true
        }
        val sessionControls = status.active
        val identity = stack().apply {
            val size = if (wide) 74 else 112
            put(Brand(context), w = dp(size), h = dp(size))
            put(heading, if (wide) 14 else 28)
            val detail = when {
                current == Step.CONNECTING -> "После подключения можно говорить"
                status.active && OverlayService.instance?.overlayLocked == true -> "Идёт общий доступ · плавающая кнопка и субтитры поверх окон"
                status.active && OverlayService.instance?.overlayVisible == true -> "Идёт общий доступ · нажмите плавающую кнопку для управления"
                status.active && !OverlayService.notificationsVisible(context) -> "Уведомления отключены; вернитесь сюда, чтобы остановить общий доступ"
                status.active -> "Идёт общий доступ к экрану · остановить можно из уведомления"
                current == Step.MIC -> "Используется только во время сеанса; микрофон можно отключить в любой момент"
                current == Step.READY -> "После подтверждения общего доступа к экрану можно говорить непрерывно"
                current == Step.RETRY -> OverlayService.failure
                else -> ""
            }
            if (detail.isNotEmpty()) put(label(detail, 16, muted), 12)
        }
        val controls = stack().apply {
            val vertical = !wide && resources.configuration.fontScale > 1.55f
            // Переключатель «Обычный/Быстрый» — скорость Skydive-сессии GPT
            // (FastestAccess, только ChatGPT Pro Max). При внешнем провайдере
            // и при пустой настройке скрыт: мёртвых GPT-контролов нет.
            if (visHome.showSpeedToggle) {
                put(stack(vertical).apply {
                    background = shape(soft, 28)
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    for (option in listOf("Обычный", "Быстрый")) {
                        val selected = (option == "Быстрый") == fast
                        val item = label(option, 16, if (selected) ink else muted, selected).apply {
                            isSelected = selected
                            action(if (selected) paper else android.graphics.Color.TRANSPARENT) {
                                if (!selected) fastest.select(!fast)
                            }
                            if (selected) elevation = dp(1).toFloat()
                        }
                        if (vertical) put(item) else put(item, w = 0, weight = 1f)
                    }
                }, w = if (wide) MATCH_PARENT else minOf(dp(260), dp(resources.configuration.screenWidthDp - 48)))
                val hint = listOfNotNull(if (fast) FastestAccess.NOTICE else null,
                    if (status.active) "Изменение скорости вступит в силу в следующем сеансе" else null).joinToString(" · ")
                put(label(hint, 15, muted).apply { minimumHeight = dp(28) }, 6)
            }
            if (sessionControls && OverlayService.instance?.overlayLocked == true) {
                put(button("Разблокировать плавающую кнопку") { OverlayService.instance?.setOverlayLocked(false) }, 8)
            }
            if (sessionControls && current != Step.CONNECTING) {
                // Keep Stop attached so a tap immediately after Mute cannot be lost during layout.
                fun muteLabel(step: Step) = when (step) {
                    Step.VOICE_PAUSED -> "Возобновить голос"
                    Step.MUTED -> "Включить микрофон"
                    else -> "Выключить микрофон"
                }
                lateinit var muteButton: TextView
                muteButton = button(muteLabel(current)) {
                    if (status.active) {
                        if (rendered == Step.VOICE_PAUSED) OverlayService.instance?.resumeVoice()
                        else OverlayService.instance?.setMicrophoneMuted(rendered != Step.MUTED)
                        val next = step()
                        heading.text = next.title
                        muteButton.text = muteLabel(next)
                        rendered = next
                    }
                }
                val silent = OverlayService.instance?.speakerSilent == true
                val soundButton = button(if (silent) "Включить звук помощника" else "Выключить звук помощника") {
                    OverlayService.instance?.setSpeakerSilent(!silent)
                }
                if (vertical) {
                    put(muteButton, 8)
                    put(soundButton, 8)
                } else put(stack(false).apply {
                    put(muteButton, w = 0, weight = 1f)
                    put(View(context), w = dp(8), h = 1)
                    put(soundButton, w = 0, weight = 1f)
                }, 8)
            }
            val checking = fastest.checking && !status.active
            val refreshing = signIn.refreshing && !status.active
            val action = when {
                checkingRoot -> "Проверка Root…"
                checking -> "Проверка доступа к ускоренному режиму…"
                refreshing -> "Обновление состояния входа…"
                capturing -> "Ожидание разрешения…"
                else -> current.action
            }
            if (visHome.showGptControls && !textControlOnly) {
                put(button(action, true) {
                    if (sessionControls) {
                        if (status.active) OverlayService.instance?.stopSession("user_stop")
                    } else if (current == step() && !capturing) beginVoice()
                }.apply { isEnabled = !capturing && !checking && !refreshing && !checkingRoot }, 16)
            }
            if (visHome.showWizardPrompt) {
                put(button("Выбрать модель", true) { show(Page.ONBOARD) }, 16)
                put(label(
                    "Сначала выберите модель: провайдера по API-ключу (включая Cue/Manus) или локальную офлайн-модель.",
                    15, muted,
                ).apply { gravity = Gravity.START }, 6)
            }
            if (visHome.showExternalControls) {
                // Чеклист первого запуска: модель выбрана (шаг 1) → включить
                // службу (шаг 2) → готово. Без службы текстовому/голосовому
                // агенту нечем выполнять команды. Один рендер статуса:
                // строка службы ровно одна, блок включения только при OFF.
                val accessStatus = com.skyphone.overlay.ui.systemInputStatus(this@MainActivity, rootMode)
                val homeSnap = com.skyphone.overlay.ui.permissionSnapshot(this@MainActivity, rootMode)
                val homeRender = com.skyphone.overlay.ai.AccessibilityGuide.statusRender(accessStatus, homeSnap)
                put(label(
                    homeRender.serviceLineRu,
                    15,
                    if (homeRender.showEnableButton) alert else muted,
                    bold = true,
                ).apply { gravity = Gravity.START }, 8)
                put(label(
                    homeRender.permissionLinesRu.joinToString("\n"),
                    14, muted,
                ).apply { gravity = Gravity.START }, 6)
                if (homeRender.showEnableButton) {
                    put(button("Включить службу") {
                        open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }, 8)
                    put(label(
                        com.skyphone.overlay.ai.AccessibilityGuide.ENABLE_HINT_RU,
                        14, muted,
                    ).apply { gravity = Gravity.START }, 6)
                }
                // Одно нажатие = сразу живой цикл выбранного провайдера, без
                // перекидывания в настройки и без промежуточных страниц.
                // При включённой службе и разрешённом микрофоне кнопка сразу
                // слушает; повторное нажатие останавливает цикл.
                lateinit var homeVoiceButton: View
                fun refreshHomeVoiceButton() {
                    ((homeVoiceButton as? android.widget.LinearLayout)
                        ?.getChildAt(1) as? android.widget.TextView)?.text =
                        com.skyphone.overlay.ai.homeVoiceButtonTitleRu(com.skyphone.overlay.ai.VoiceLoopSession.isOn())
                    val on = com.skyphone.overlay.ai.VoiceLoopSession.isOn()
                    // Группа иконка+текст — LinearLayout внутри кнопки:
                    // иконку меняет ImageView (первый ребёнок группы), текст —
                    // второй. Compound drawable не используется (см. фикс
                    // разрыва mic/текст на скрине 0.3.20).
                    val iconView = (homeVoiceButton as? android.widget.LinearLayout)
                        ?.getChildAt(0) as? android.widget.ImageView
                    iconView?.setImageDrawable(if (on) homeVoiceGlyph(true) else homeVoiceGlyph(false))
                    homeLoopStatus.text = com.skyphone.overlay.ai.VoiceLoop.statusLineRu(com.skyphone.overlay.ai.VoiceLoopSession.state)
                }
                homeVoiceButton = buttonWithIcon(
                    if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) Glyph.STOP else Glyph.MIC,
                    com.skyphone.overlay.ai.homeVoiceButtonTitleRu(com.skyphone.overlay.ai.VoiceLoopSession.isOn()), true) {
                    val snap = com.skyphone.overlay.ui.permissionSnapshot(this@MainActivity, rootMode)
                    val permanentlyDenied = !snap.micGranted &&
                        prefs.getBoolean("mic_asked", false) &&
                        !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                    val act = com.skyphone.overlay.ai.voiceStartAction(
                        loopOn = com.skyphone.overlay.ai.VoiceLoopSession.isOn(),
                        providerConfigured = externalReady,
                        recognitionAvailable = snap.recognitionAvailable,
                        serviceOn = snap.serviceOn,
                        micGranted = snap.micGranted,
                        micPermanentlyDenied = permanentlyDenied,
                    )
                    when (act) {
                        com.skyphone.overlay.ai.VoiceStartAction.STOP_LOOP -> {
                            com.skyphone.overlay.ui.AppVoiceSession.stopLoopExplicitly()
                            com.skyphone.overlay.ui.cancelPhoneAgent()
                            homeVoiceStatus.text = "Живой голосовой цикл выключен."
                            refreshHomeVoiceButton()
                        }
                        com.skyphone.overlay.ai.VoiceStartAction.START_LOOP -> {
                            com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.START_BY_USER)
                            // Цикл включён из Activity: сразу поднимаем фоновый
                            // сервис (microphone|mediaPlayback при доступном
                            // микрофоне), чтобы слушание/озвучка жили и поверх
                            // других приложений, когда экран покажут телефону.
                            val micUsableStart = snap.micGranted && com.skyphone.overlay.ai.PermissionStatuses.micUsable(
                                micGranted = true,
                                appOp = com.skyphone.overlay.ui.micAppOpStatus(this@MainActivity),
                            )
                            com.skyphone.overlay.service.VoiceLoopService.startIfMicUsable(
                                this@MainActivity, micUsable = micUsableStart,
                            )
                            homeVoiceStatus.text = "Слушаю… скажите задачу телефону"
                            homeVoiceStatus.setTextColor(muted)
                            refreshHomeVoiceButton()
                            // Порядок TTS-then-listen: приветствие произносится
                            // ДО первого слушания (слушание — из onDone озвучки),
                            // а не одновременно: по логу устройства одновременный
                            // старт давал ошибку 13 в ту же миллисекунду.
                            val plain = com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this@MainActivity)
                            if (plain.getBoolean("voice_auto_speak", true)) {
                                this@MainActivity.speakRussianPublic(
                                    "Живой голосовой цикл включён. Скажите задачу.",
                                    onError = {},
                                    onDone = {
                                        if (com.skyphone.overlay.ai.VoiceLoopSession.isOn()) {
                                            appVoice.requestPermissionOrListen()
                                        }
                                    },
                                )
                            } else {
                                appVoice.requestPermissionOrListen()
                            }
                        }
                        com.skyphone.overlay.ai.VoiceStartAction.REQUEST_MIC -> {
                            // Прямо из этого нажатия, без настроек: системный
                            // диалог разрешения; после разрешения слушание
                            // стартует само (onPermissionResult код 220).
                            prefs.edit().putBoolean("mic_asked", true).apply()
                            com.skyphone.overlay.ai.VoiceLoopSession.apply(com.skyphone.overlay.ai.VoiceLoop.Event.START_BY_USER)
                            homeVoiceStatus.text = "Разрешите микрофон — и сразу скажите задачу телефону."
                            refreshHomeVoiceButton()
                            appVoice.requestPermissionOrListen()
                        }
                        com.skyphone.overlay.ai.VoiceStartAction.OPEN_APP_SETTINGS -> {
                            homeVoiceStatus.text = "Микрофон запрещён. Разрешите его кнопкой ниже и нажмите кнопку голоса ещё раз."
                            homeVoiceStatus.setTextColor(alert)
                            refreshHomeVoiceButton()
                        }
                        com.skyphone.overlay.ai.VoiceStartAction.RECOGNITION_UNAVAILABLE -> {
                            homeVoiceStatus.text = com.skyphone.overlay.ai.AccessibilityGuide.RECOGNITION_UNAVAILABLE_RU
                            homeVoiceStatus.setTextColor(alert)
                            refreshHomeVoiceButton()
                        }
                        com.skyphone.overlay.ai.VoiceStartAction.OPEN_ONBOARDING -> show(Page.ONBOARD)
                        com.skyphone.overlay.ai.VoiceStartAction.SHOW_ENABLE_SERVICE -> {
                            homeVoiceStatus.text = "Сначала включите службу кнопкой выше — без неё выполнять команды некому. Цикл после включения начнётся с той же кнопки голоса."
                            homeVoiceStatus.setTextColor(alert)
                            refreshHomeVoiceButton()
                        }
                    }
                }
                put(homeVoiceButton, 8)
                // Вторичное действие только когда микрофон запрещён навсегда:
                // основной сценарий кнопкой выше не подменяется.
                val micSnap = com.skyphone.overlay.ui.permissionSnapshot(this@MainActivity, rootMode)
                val micPermanentlyDeniedHome = !micSnap.micGranted &&
                    prefs.getBoolean("mic_asked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                if (micPermanentlyDeniedHome) {
                    put(button("Открыть настройки приложения") {
                        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }, 8)
                }
                put(label(
                    "Нажмите и скажите задачу — приложение увидит экран, выполните шаги и озвучит результат, затем снова будет слушать. Цикл не выключается от ухода со страницы и перехода в другие приложения: показывать экран можно дальше. Остановка — повторным нажатием этой кнопки или словом «стоп».",
                    15, muted,
                ).apply { gravity = Gravity.START }, 6)
                put(homeLoopStatus, 6)
                put(homeVoiceStatus, 4)
            }
            if (visHome.showGptControls && !textControlOnly) {
                // GPT-контролы только когда выбран ChatGPT/Skydive.
                put(button("Голосовая сессия ChatGPT") {
                    if (current == step() && !capturing) beginVoice()
                }, 8)
                put(label(
                    "Голосовая сессия ChatGPT Skydive: модель видит экран и действует голосом в реальном времени.",
                    15, muted,
                ).apply { gravity = Gravity.START }, 6)
            }
        }
        if (wide) {
            put(stack(false).apply {
                put(identity, w = 0, weight = 1f)
                put(View(context), w = dp(20), h = 1)
                put(controls, w = 0, weight = 1f)
            }, 12, weight = 1f)
        } else {
            // Фиксированные отступы БЕЗ weight: внутри fillViewport ScrollView
            // весовые спейсеры распределяют всю высоту экрана и контент
            // «тонет» в пустой полосе на полэкрана (дефект 0.3.18 на экране
            // голосового управления). Корень home() теперь gravity=TOP.
            put(View(context), h = dp(24))
            put(identity)
            put(View(context), h = dp(36))
            put(controls)
        }
    }

    fun toggleRootMode() {
        if (status.active || capturing) {
            toast("Сначала остановите сеанс, затем смените способ управления")
            return
        }
        if (checkingRoot) return
        if (rootMode) {
            prefs.edit().putBoolean(ROOT_MODE, false).apply()
            show(page)
            return
        }
        val fromHome = page == Page.HOME
        skyDialogBuilder(this)
            .setTitle("Включить режим Root?")
            .setMessage("После предоставления разрешения Skynet будет использовать Root для касаний и нажатий клавиш, поэтому включать специальные возможности не потребуется. Текст, который нельзя ввести напрямую, например на китайском, будет вставлен через буфер обмена.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Проверить и включить") { _, _ ->
                checkingRoot = true
                show(page)
                scope.launch {
                    try {
                        RootInputConnection.open(packageCodePath).close()
                        prefs.edit().putBoolean(ROOT_MODE, true).apply()
                        toast("Режим Root включён")
                    } catch (e: RootInputException) {
                        toast(e.message.orEmpty())
                    } finally {
                        checkingRoot = false
                        if (isActive && page in setOf(Page.HOME, Page.SETTINGS)) show(page)
                    }
                    if (rootMode && fromHome && resumed && page == Page.HOME && !status.active) beginVoice()
                }
            }.showSky()
    }

    private var inputTest: Job? = null

    fun testInput(input: EditText, gestures: Boolean = false) {
        if (inputTest?.isActive == true) return
        inputTest = scope.launch { checkInput(input, gestures) }
    }

    fun beginVoice() {
        if (checkingRoot) return
        accessDeadline = 0
        opened = SystemClock.elapsedRealtime()
        permissionTime = 0
        val creds = AuthManager.load(this)
        if (account == Account.READY && creds != null && creds.isExpired()) {
            if (creds.refreshToken.isNullOrBlank()) {
                OverlayService.markAccountRejected()
                refreshAccount()
            } else if (!signIn.refreshing) {
                show(Page.HOME)
                signIn.ensureFreshSession { outcome ->
                    when (outcome) {
                        is RefreshOutcome.Fresh, is RefreshOutcome.Refreshed -> {
                            refreshAccount()
                            if (resumed && page == Page.HOME) proceed(step())
                        }
                        is RefreshOutcome.ReauthRequired -> {
                            OverlayService.markAccountRejected()
                            signIn.cancel(outcome.message)
                            refreshAccount()
                            if (resumed) show(Page.ACCOUNT)
                        }
                        is RefreshOutcome.TransientFailure -> {
                            if (resumed) {
                                show(Page.HOME)
                                toast(outcome.message)
                            }
                        }
                    }
                }
                return
            } else return
        }
        proceed(step())
    }

    private fun prompt(step: Step) {
        waiting = step
        promptAt = SystemClock.elapsedRealtime()
    }

    private fun endPrompt() {
        permissionTime += SystemClock.elapsedRealtime() - promptAt
        waiting = null
    }

    private fun proceed(current: Step) {
        when (current) {
            Step.ACCOUNT, Step.EXPIRED -> {
                if (!signIn.waiting && !signIn.exchanging) signIn.start(this)
                show(Page.ACCOUNT)
            }
            Step.MIC -> {
                if (prefs.getBoolean("mic_asked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    toast("Разрешите использование микрофона в настройках разрешений")
                    prompt(Step.MIC)
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } else {
                    prefs.edit().putBoolean("mic_asked", true).apply()
                    prompt(current)
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
                }
            }
            Step.ACCESS -> skyDialogBuilder(this)
                .setTitle(current.title)
                .setMessage("Включите Skynet в настройках специальных возможностей, чтобы разрешить касания, свайпы и ввод текста по команде. На телефонах с Root также можно использовать режим Root.")
                .setNeutralButton("Использовать Root") { _, _ -> toggleRootMode() }
                .setPositiveButton("Настройки специальных возможностей") { _, _ ->
                    prompt(current)
                    open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }.setNegativeButton("Позже", null).showSky()
            Step.CONNECTING, Step.LIVE, Step.RUNNING, Step.MUTED, Step.VOICE_PAUSED ->
                OverlayService.instance?.stopSession("user_stop")
            Step.READY, Step.CANCELLED, Step.RETRY -> {
                if (!prefs.getBoolean("asked_notify", false) &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    prefs.edit().putBoolean("asked_notify", true).apply()
                    prompt(Step.READY)
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFY)
                } else if (!prefs.getBoolean("asked_overlay", false) && !Settings.canDrawOverlays(this)) {
                    askOverlayPermission()
                } else capture()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Разрешение микрофона для голосового ввода на странице чата (код 220).
        if (requestCode == com.skyphone.overlay.ui.VOICE_PERMISSION_REQUEST) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            com.skyphone.overlay.ui.onVoicePermissionResult(granted)
            return
        }
        if ((requestCode != MIC && requestCode != NOTIFY) || waiting == null) return
        endPrompt()
        if (requestCode == MIC && !hasMic()) toast("Микрофон не включён; разрешение можно выдать снова на главном экране")
        else resumingVoice = true
    }

    fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { toast("Не удалось открыть; перейдите через системные настройки") }
    }

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun askOverlayPermission() {
        prompt(Step.READY)
        skyDialogBuilder(this)
            .setTitle("Разрешить отображение поверх других приложений?")
            .setMessage("После перехода в другое приложение вы сможете видеть текстовые ответы, пометки на экране и длительность сеанса, а также в любой момент остановить его. При общем доступе ко всему экрану эти элементы тоже будут видны на общем экране.\n\nВ системных настройках выберите Skynet и разрешите отображение поверх других приложений.")
            .setPositiveButton("Перейти в настройки") { _, _ ->
                prefs.edit { putBoolean("asked_overlay", true) }
                if (openOverlaySettings()) resumingVoice = true
                else {
                    endPrompt()
                    capture()
                }
            }
            .setNegativeButton("Не включать сейчас") { _, _ ->
                prefs.edit { putBoolean("asked_overlay", true) }
                endPrompt()
                capture()
            }
            .setOnCancelListener { endPrompt() }
            .showSky()
    }

    fun openOverlaySettings(): Boolean = runCatching {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
    }.onFailure { toast("В системных настройках включите разрешение на плавающее окно для Skynet") }.isSuccess

    private fun capture() {
        if (capturing || status.active) return
        if (fastest.selected) fastest.request { requestProjection(it) } else requestProjection(null)
    }

    @Suppress("DEPRECATION")
    private fun requestProjection(authorization: String?) {
        if (!resumed || page != Page.HOME || capturing || status.active) return
        receipt = authorization
        capturing = true
        scope.launch(Dispatchers.Default) {
            runCatching { SkydiveRtcClient.initialize(applicationContext) }
        }
        prompt(Step.CANCELLED)
        show(Page.HOME)
        val manager = getSystemService(MediaProjectionManager::class.java)
        runCatching {
            val request = if (Build.VERSION.SDK_INT >= 34 && !prefs.getBoolean("single_app", false)) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
            startActivityForResult(request, CAPTURE)
        }.onFailure {
            capturing = false
            endPrompt()
            cancelled = true
            show(Page.HOME)
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == LOCAL_MODEL_REQUEST) {
            if (resultCode == RESULT_OK) handleLocalModelResult(data)
            return
        }
        if (requestCode == CAPTURE && capturing) {
            endPrompt()
            capturing = false
            cancelled = resultCode != RESULT_OK || data == null
            if (!cancelled) grant = data
            show(Page.HOME)
        }
    }
}
