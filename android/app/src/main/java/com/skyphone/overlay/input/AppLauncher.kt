package com.skyphone.overlay.input

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings

internal data class LaunchCandidate(
    val packageName: String,
    val label: String,
)

internal enum class AppLaunchResolution {
    EXACT_PACKAGE,
    EXACT_LABEL,
    ALIAS_PACKAGE,
    ALIAS_LABEL,
    UNIQUE_PARTIAL_LABEL,
    SETTINGS,
    CAMERA,
    NOT_FOUND,
    AMBIGUOUS,
    DEFAULT_BROWSER,
}

private fun brandKey(brand: String): String = when (brand.trim().lowercase()) {
    "oppo", "oneplus", "realme" -> "oppo"
    "xiaomi", "redmi", "poco" -> "xiaomi"
    "vivo", "iqoo" -> "vivo"
    "huawei", "honor" -> "huawei"
    "samsung" -> "samsung"
    else -> "generic"
}

private fun oemCandidates(brand: String, table: Map<String, List<String>>): List<String> {
    val preferred = table[brandKey(brand)].orEmpty()
    val generic = table["generic"].orEmpty()
    return (preferred + generic).distinct()
}

private val CALCULATOR_PACKAGES = mapOf(
    "oppo" to listOf("com.coloros.calculator"),
    "xiaomi" to listOf("com.miui.calculator"),
    "vivo" to listOf("com.vivo.calculator"),
    "huawei" to listOf("com.huawei.calculator"),
    "samsung" to listOf("com.sec.android.app.popupcalculator"),
    "generic" to listOf(
        "com.google.android.calculator",
        "com.android.calculator2",
        "com.coloros.calculator",
        "com.miui.calculator",
        "com.sec.android.app.popupcalculator",
    ),
)

private val FILES_PACKAGES = mapOf(
    "oppo" to listOf("com.coloros.filemanager"),
    "xiaomi" to listOf("com.android.fileexplorer"),
    "vivo" to listOf("com.vivo.filemanager"),
    "huawei" to listOf("com.huawei.filemanager"),
    "samsung" to listOf("com.sec.android.app.myfiles"),
    "generic" to listOf(
        "com.google.android.documentsui",
        "com.android.fileexplorer",
        "com.coloros.filemanager",
    ),
)

private val CLOCK_PACKAGES = mapOf(
    "oppo" to listOf("com.coloros.alarmclock"),
    "xiaomi" to listOf("com.android.deskclock"),
    "vivo" to listOf("com.vivo.deskclock"),
    "huawei" to listOf("com.huawei.deskclock"),
    "samsung" to listOf("com.sec.android.app.clockpackage"),
    "generic" to listOf(
        "com.google.android.deskclock",
        "com.android.deskclock",
        "com.coloros.alarmclock",
    ),
)

private val CALENDAR_PACKAGES = mapOf(
    "oppo" to listOf("com.coloros.calendar"),
    "xiaomi" to listOf("com.miui.calendar"),
    "vivo" to listOf("com.vivo.calendar"),
    "huawei" to listOf("com.huawei.calendar"),
    "samsung" to listOf("com.samsung.android.calendar"),
    "generic" to listOf("com.google.android.calendar"),
)

private val APP_ALIASES: List<Pair<List<String>, List<String>>> = listOf(
    listOf("微信", "wechat", "weixin") to listOf("com.tencent.mm"),
    listOf("支付宝", "alipay") to listOf("com.eg.android.AlipayGphone"),
    listOf("qq") to listOf("com.tencent.mobileqq"),
    listOf("抖音", "douyin", "tiktok") to listOf("com.ss.android.ugc.aweme"),
    listOf("淘宝", "taobao") to listOf("com.taobao.taobao"),
    listOf("京东", "jd") to listOf("com.jingdong.app.mall"),
    listOf("拼多多", "pinduoduo") to listOf("com.xunmeng.pinduoduo"),
    listOf("美团", "meituan") to listOf("com.sankuai.meituan"),
    listOf("高德地图", "高德", "amap") to listOf("com.autonavi.minimap"),
    listOf("百度地图", "baidumap") to listOf("com.baidu.BaiduMap"),
    listOf("b站", "哔哩哔哩", "bilibili") to listOf("tv.danmaku.bili"),
    listOf("小红书", "xiaohongshu", "rednote") to listOf("com.xingin.xhs"),
    listOf("微博", "weibo") to listOf("com.sina.weibo"),
    listOf("网易云音乐", "netease") to listOf("com.netease.cloudmusic"),
    listOf("qq音乐") to listOf("com.tencent.qqmusic"),
    listOf("浏览器", "chrome") to listOf("com.android.chrome"),
    listOf("电话", "拨号", "phone", "dialer") to listOf("com.android.dialer"),
    listOf("短信", "信息", "messages") to listOf("com.google.android.apps.messaging"),
    // Русские названия (голос/запасной разбор модели): «настройки» и «галерея»
    // резолвятся ниже через SETTINGS / gallery-пакеты; здесь — остальные алиасы.
    listOf("браузер") to listOf("com.android.chrome", "org.mozilla.firefox", "com.opera.browser", "com.opera.mini.native", "org.mozilla.focus", "com.brave.browser", "com.microsoft.emmx", "com.yandex.browser"),
    listOf("телефон") to listOf("com.android.dialer"),
    listOf("сообщения") to listOf("com.google.android.apps.messaging"),
    listOf("контакты") to listOf("com.android.contacts", "com.google.android.contacts"),
    listOf("заметки") to listOf("com.google.android.apps.docs.editors.notes", "com.android.notes"),
)

internal fun aliasLabels(query: String): List<String> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return emptyList()
    val group = APP_ALIASES.firstOrNull { (names, _) -> q in names }?.first ?: when (q) {
        "文件", "文件管理", "files", "filemanager" -> listOf("文件", "文件管理", "files", "filemanager")
        "日历", "calendar" -> listOf("日历", "calendar")
        "时钟", "闹钟", "clock", "alarm" -> listOf("时钟", "闹钟", "clock", "alarm")
        "计算器", "calculator", "calc" -> listOf("计算器", "calculator", "calc")
        "галерея", "фотографии", "фото", "gallery", "photos" ->
            listOf("галерея", "фотографии", "фото", "gallery", "photos")
        "файлы", "проводник", "files" -> listOf("файлы", "проводник", "files")
        "календарь", "calendar" -> listOf("календарь", "calendar")
        "часы", "будильник", "clock" -> listOf("часы", "будильник", "clock")
        "калькулятор", "calculator", "calc" -> listOf("калькулятор", "calculator", "calc")
        else -> return emptyList()
    }
    return group.filter { !it.equals(q, ignoreCase = true) }
}

internal fun aliasPackageCandidates(query: String, brand: String): List<String> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return emptyList()
    APP_ALIASES.firstOrNull { (names, _) -> q in names }?.let { return it.second }
    return when (q) {
        "文件", "文件管理", "files", "filemanager" -> oemCandidates(brand, FILES_PACKAGES)
        "日历", "calendar" -> oemCandidates(brand, CALENDAR_PACKAGES)
        "时钟", "闹钟", "clock", "alarm" -> oemCandidates(brand, CLOCK_PACKAGES)
        "计算器", "calculator", "calc" -> oemCandidates(brand, CALCULATOR_PACKAGES)
        "галерея", "фотографии", "фото", "gallery", "photos" -> oemCandidates(brand, GALLERY_PACKAGES)
        "файлы", "проводник", "files" -> oemCandidates(brand, FILES_PACKAGES)
        "календарь", "calendar" -> oemCandidates(brand, CALENDAR_PACKAGES)
        "часы", "будильник", "clock" -> oemCandidates(brand, CLOCK_PACKAGES)
        "калькулятор", "calculator", "calc" -> oemCandidates(brand, CALCULATOR_PACKAGES)
        else -> emptyList()
    }
}

/** Пакеты галереи по брендам (русское «галерея»/«фотографии»). */
private val GALLERY_PACKAGES = mapOf(
    "oppo" to listOf("com.coloros.gallery3d", "com.oneplus.gallery"),
    "xiaomi" to listOf("com.miui.gallery"),
    "vivo" to listOf("com.vivo.gallery"),
    "huawei" to listOf("com.huawei.photos"),
    "samsung" to listOf("com.sec.android.gallery3d", "com.samsung.android.gallery3d"),
    "generic" to listOf(
        "com.google.android.apps.photos",
        "com.android.gallery3d",
        "com.miui.gallery",
        "com.coloros.gallery3d",
        "com.sec.android.gallery3d",
    ),
)

internal fun selectAppLaunch(
    query: String,
    hasPackageLaunchIntent: (String) -> Boolean,
    brand: String = "",
    defaultBrowserPackage: () -> String? = { null },
    launcherCandidates: () -> List<LaunchCandidate>,
): Pair<AppLaunchResolution, LaunchCandidate?> {
    val q = query.trim()
    if (q.isEmpty()) return AppLaunchResolution.NOT_FOUND to null
    when (q.lowercase()) {
        "settings", "setting", "设置", "настройки", "настройка" ->
            return AppLaunchResolution.SETTINGS to null
        "camera", "拍照", "相机", "камера", "камеру", "камерой" ->
            return AppLaunchResolution.CAMERA to null
    }
    if (hasPackageLaunchIntent(q)) {
        return AppLaunchResolution.EXACT_PACKAGE to LaunchCandidate(q, "")
    }
    val candidates = launcherCandidates().distinctBy { it.packageName }
    val exact = candidates.filter { it.label.equals(q, ignoreCase = true) }
    if (exact.size == 1) return AppLaunchResolution.EXACT_LABEL to exact.single()
    if (exact.size > 1) return AppLaunchResolution.AMBIGUOUS to null
    // «браузер» без явного имени = системный браузер по умолчанию (0.3.23).
    // Лог 23:54: алиасы знали только Chrome/Firefox, на устройстве с Opera
    // launch_app падал app_not_found три раза подряд. Порядок: дефолтный
    // браузер системы (если задан вызывающим) → известные браузеры →
    // единственный браузер среди лаунчер-кандидатов.
    if (q.lowercase() in BROWSER_QUERIES) {
        defaultBrowserPackage()?.takeIf { it.isNotBlank() && hasPackageLaunchIntent(it) }?.let { pkg ->
            return AppLaunchResolution.DEFAULT_BROWSER to LaunchCandidate(pkg, "")
        }
        aliasPackageCandidates(q, brand).firstOrNull(hasPackageLaunchIntent)?.let { pkg ->
            return AppLaunchResolution.ALIAS_PACKAGE to LaunchCandidate(pkg, "")
        }
        val installedBrowsers = candidates.filter { it.packageName in KNOWN_BROWSER_PACKAGES }
        if (installedBrowsers.size == 1) {
            return AppLaunchResolution.ALIAS_PACKAGE to installedBrowsers.single()
        }
    }
    aliasPackageCandidates(q, brand).firstOrNull(hasPackageLaunchIntent)?.let { pkg ->
        return AppLaunchResolution.ALIAS_PACKAGE to LaunchCandidate(pkg, "")
    }
    val synonyms = aliasLabels(q)
    if (synonyms.isNotEmpty()) {
        val bySynonym = candidates.filter { c -> synonyms.any { c.label.equals(it, ignoreCase = true) } }
        if (bySynonym.size == 1) return AppLaunchResolution.ALIAS_LABEL to bySynonym.single()
        if (bySynonym.size > 1) return AppLaunchResolution.AMBIGUOUS to null
    }
    val partial = candidates.filter { it.label.contains(q, ignoreCase = true) }
    if (partial.size == 1) return AppLaunchResolution.UNIQUE_PARTIAL_LABEL to partial.single()
    if (partial.size > 1) return AppLaunchResolution.AMBIGUOUS to null
    return AppLaunchResolution.NOT_FOUND to null
}

/** Запросы «браузер по умолчанию» (без явного Chrome/Opera/… в фразе). */
internal val BROWSER_QUERIES = setOf("браузер", "browser", "浏览器")

/** Известные браузерные пакеты — для фолбэка «единственный браузер установлен». */
internal val KNOWN_BROWSER_PACKAGES = setOf(
    "com.android.chrome", "org.mozilla.firefox", "org.mozilla.focus",
    "com.opera.browser", "com.opera.mini.native", "com.brave.browser",
    "com.microsoft.emmx", "com.yandex.browser", "com.android.browser",
    "com.google.android.apps.chrome",
)

/**
 * Системный браузер по умолчанию для запроса «браузер» (0.3.23):
 * ACTION_VIEW + BROWSABLE резолв http(s)-ссылки. Если система не отдала
 * ничего — null, и выбор идёт по известным пакетам/единственному браузеру.
 */
internal fun defaultBrowserPackage(context: Context): String? {
    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com"))
        .addCategory(Intent.CATEGORY_BROWSABLE)
    val resolved = runCatching { context.packageManager.resolveActivity(intent, 0) }.getOrNull()
    return resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() }
}

internal object AppLauncher {
    const val SUCCEEDED = "succeeded"
    const val NOT_FOUND = "app_not_found"
    const val AMBIGUOUS = "app_ambiguous"
    const val LAUNCH_FAILED = "app_launch_failed"

    fun launch(
        context: Context,
        raw: String,
        defaultBrowserPackage: () -> String? = { defaultBrowserPackage(context) },
    ): String {
        val pm = context.packageManager
        val (resolution, candidate) = selectAppLaunch(
            query = raw,
            defaultBrowserPackage = defaultBrowserPackage,
            hasPackageLaunchIntent = { pkg ->
                runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            },
            launcherCandidates = {
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                runCatching {
                    pm.queryIntentActivities(launcherIntent, 0).map { info ->
                        LaunchCandidate(
                            packageName = info.activityInfo.packageName,
                            label = info.loadLabel(pm).toString(),
                        )
                    }
                }.getOrDefault(emptyList())
            },
            brand = Build.BRAND.orEmpty(),
        )
        if (resolution == AppLaunchResolution.NOT_FOUND) return NOT_FOUND
        if (resolution == AppLaunchResolution.AMBIGUOUS) return AMBIGUOUS
        val intent = when (resolution) {
            AppLaunchResolution.SETTINGS -> Intent(Settings.ACTION_SETTINGS)
            AppLaunchResolution.CAMERA -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            else -> candidate?.let { runCatching { pm.getLaunchIntentForPackage(it.packageName) }.getOrNull() }
        } ?: return NOT_FOUND
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); SUCCEEDED }.getOrDefault(LAUNCH_FAILED)
    }
}
