package com.worddrill.app.util

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.worddrill.app.BuildConfig
import com.worddrill.app.R
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 离线语音包（独立安装的 TTS 引擎 App）。
 *
 * 为什么是「另一个 App」而不是主包里带原生库：
 * Android 10 起不允许从可写目录 dlopen 原生库，sherpa-onnx 的 .so 必须打进某个 APK 的
 * lib/ 里才能加载。所以它做成一个标准 TTS 引擎（com.worddrill.tts），主包只负责
 * 「下载 → 校验 → 拉起安装器 → 记状态」这几件事，主包体积几乎不变。
 *
 * 清单 tts-engine.json 与更新清单同一套路（Gitee raw 优先、CF Pages 兜底），
 * 这样引擎单独升级不用发主 App 版本。
 *
 * 界面部分在 [TtsPackSheet]（底部弹层）；这里只留状态查询、清单拉取和卸载动作。
 */
object TtsPack {

    /** 引擎 APK 的包名，改这里要同步改 Tts.kt 和主 App 的 <queries>。 */
    const val ENGINE_PACKAGE = "com.worddrill.tts"

    /** 卸载流程结束的广播（系统通过 PendingIntent 回发）。 */
    const val ACTION_UNINSTALL_STATUS = "com.worddrill.app.action.TTS_PACK_UNINSTALL_STATUS"

    private const val PREFS = "tts_pack"
    private const val KEY_LAST_CHECK = "last_check"
    private const val CHECK_INTERVAL_MS = 2L * 60 * 60 * 1000

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val size: Long = 0L,
        val md5: String = "",
        val content: String = "",
    )

    /** 弹层要展示的状态；抽成枚举是为了能单测，不用起界面。 */
    enum class SheetMode {
        /** 32 位设备，装不了。 */
        UNSUPPORTED,

        /** 没装，而且清单也没拉到（断网），不给下载按钮，避免下到错误页面。 */
        NO_MANIFEST,

        /** 没装，可以下载。 */
        NOT_INSTALLED,

        /** 装了，没有新版。 */
        INSTALLED,

        /** 装了，清单里有更新的版本。 */
        UPDATE,
    }

    /** 设备的 ABI 能不能跑它；32 位机器直接不给入口，免得装个用不了的包。 */
    fun isSupported(): Boolean = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    /** 已安装的版本号；没装返回 0。 */
    fun installedVersion(context: Context): Int = runCatching {
        val info = context.packageManager.getPackageInfo(ENGINE_PACKAGE, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
    }.getOrDefault(0)

    fun isInstalled(context: Context): Boolean = installedVersion(context) > 0

    /** 状态推导，纯函数，单测覆盖。 */
    internal fun modeFor(supported: Boolean, installed: Int, newest: Info?): SheetMode = when {
        !supported -> SheetMode.UNSUPPORTED
        installed > 0 && newest != null && newest.versionCode > installed -> SheetMode.UPDATE
        installed > 0 -> SheetMode.INSTALLED
        newest == null -> SheetMode.NO_MANIFEST
        else -> SheetMode.NOT_INSTALLED
    }

    /** 设置页那一行的右侧文案。 */
    fun label(context: Context, newest: Info?): String {
        if (!isSupported()) return context.getString(R.string.tts_pack_unsupported)
        val installed = installedVersion(context)
        return when {
            newest != null && newest.versionCode > installed -> context.getString(
                R.string.tts_pack_outdated,
                newest.versionName,
            )
            installed > 0 -> context.getString(R.string.tts_pack_installed, versionName(context))
            else -> context.getString(R.string.tts_pack_not_installed)
        }
    }

    private fun versionName(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(ENGINE_PACKAGE, 0)
        info.versionName.orEmpty()
    }.getOrDefault("")

    /** 已安装版本的显示名（如 1.0.0）；没装返回空串。 */
    fun installedName(context: Context): String = versionName(context)

    /**
     * 拉清单拿最新版。失败就返回 null（弹层里只显示本地状态，不打扰用户）。
     * 两小时内重复进设置页不重复请求。
     */
    fun newest(context: Context, force: Boolean = false): Info? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (!force && System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return null
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

        val urls = BuildConfig.TTS_ENGINE_MANIFEST
            .split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.startsWith("http") }
        var best: Info? = null
        for (url in urls) {
            val info = runCatching { fetchOne(url) }.getOrNull() ?: continue
            if (best == null || info.versionCode > best.versionCode) best = info
        }
        // 拉成功才记时间：全挂了下次进来还能重试
        if (best != null) prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        return best
    }

    private fun fetchOne(url: String): Info? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "WordDrill/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (connection.responseCode != 200) return null
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parse(text)
        } finally {
            connection.disconnect()
        }
    }

    /** 解析清单；抽出来是为了能在单测里跑，不依赖网络。 */
    internal fun parse(text: String): Info? = runCatching {
        val json = JSONObject(text)
        val code = json.optInt("versionCode", 0)
        val downloadUrl = json.optString("url", "")
        if (code <= 0 || downloadUrl.isBlank()) return null
        Info(
            versionCode = code,
            versionName = json.optString("versionName", code.toString()),
            url = downloadUrl,
            size = json.optLong("size", 0L),
            md5 = json.optString("md5", ""),
            content = json.optString("content", ""),
        )
    }.getOrNull()

    // ---------------------------------------------------------------- 交互

    /** 点「离线语音包」这一行时弹出的底部弹层。 */
    fun showDialog(activity: AppCompatActivity, newest: Info?, onChanged: () -> Unit) {
        TtsPackSheet.open(activity, newest, onChanged)
    }

    /**
     * 卸载引擎包。返回 true 表示已经把系统的卸载界面/应用信息页拉起来了。
     *
     * 以前只发 `Intent.ACTION_DELETE`，在 Android 11+ 上会因为「包可见性」解析不到
     * 系统卸载器而静默失败（看到的现象就是「点卸载没反应」）。现在三条路依次试：
     *  1. PackageInstaller.uninstall —— 系统级 API，直接弹卸载确认，不经过 Intent 解析；
     *  2. ACTION_DELETE —— 老机型 / 少数 ROM 的兜底；
     *  3. 应用详情页 —— 前两条都不行时，至少让用户能手动卸。
     */
    fun uninstall(activity: Activity): Boolean {
        val launched = runCatching {
            val status = PendingIntent.getBroadcast(
                activity,
                0,
                Intent(activity, TtsPackUninstallReceiver::class.java)
                    .setAction(ACTION_UNINSTALL_STATUS),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            activity.packageManager.packageInstaller.uninstall(ENGINE_PACKAGE, status.intentSender)
            true
        }.getOrDefault(false)
        if (launched) return true

        for ((index, intent) in uninstallIntents().withIndex()) {
            if (runCatching { activity.startActivity(intent) }.isSuccess) {
                if (index > 0) toast(activity, activity.getString(R.string.tts_pack_uninstall_manual))
                return true
            }
        }
        toast(activity, activity.getString(R.string.tts_pack_uninstall_failed))
        return false
    }

    /** 兜底的卸载入口，顺序固定，便于单测。 */
    internal fun uninstallIntents(): List<Intent> {
        val uri = Uri.parse("package:$ENGINE_PACKAGE")
        return listOf(
            Intent(Intent.ACTION_DELETE, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** 下载目录：优先外部私有目录，拿不到就退到内部目录。 */
    internal fun apkDir(context: Context): File? {
        val base = context.getExternalFilesDir("apk") ?: File(context.filesDir, "apk")
        if (base.exists()) return base
        return if (base.mkdirs()) base else null
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}