package com.worddrill.app.util

import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.worddrill.app.R
import com.worddrill.app.databinding.SheetTtsPackBinding
import java.io.File

/**
 * 离线语音包的底部弹层。
 *
 * 原来的实现是一个三按钮 AlertDialog，卸载按钮走 ACTION_DELETE；既不好看，也在
 * Android 11+ 上解析不到系统卸载器。现在换成能表达状态的弹层：
 * 大图标 + 状态 + 三点说明 + 胶囊主按钮，卸载走 PackageInstaller（见 [TtsPack.uninstall]）。
 *
 * 下载过程也从「一个只有进度条的对话框」搬进了弹层里，进度、百分比、取消都在原地。
 */
class TtsPackSheet private constructor(
    private val activity: AppCompatActivity,
    private val newest: TtsPack.Info?,
    private val onChanged: () -> Unit,
) {

    private val binding = SheetTtsPackBinding.inflate(activity.layoutInflater)

    private var sheet: BottomSheetDialog? = null
    private var downloader: ApkDownloader? = null
    private var cancelled = false

    private val mode = TtsPack.modeFor(
        supported = TtsPack.isSupported(),
        installed = TtsPack.installedVersion(activity),
        newest = newest,
    )

    fun show() {
        val dialog = BottomSheetDialog(activity, R.style.ThemeOverlay_WordDrill_BottomSheet)
        dialog.setContentView(binding.root)
        dialog.setOnDismissListener { cancelDownload() }
        sheet = dialog
        render()
        dialog.show()
        // Android 12+ 把弹层背后的页面模糊掉，半透明底色才是真的「磨砂玻璃」
        Glass.applyBlur(dialog.window)
    }

    // ---------------------------------------------------------------- 状态渲染

    private fun render() {
        binding.progressBox.visibility = View.GONE
        binding.actionBox.visibility = View.VISIBLE
        binding.secondaryRow.visibility = View.GONE
        binding.btnTest.visibility = View.GONE
        binding.btnUninstall.visibility = View.GONE
        binding.tvHint.visibility = View.GONE
        binding.featureBox.visibility = View.GONE
        binding.btnPrimary.setOnClickListener(null)
        binding.btnTest.setOnClickListener(null)
        binding.btnUninstall.setOnClickListener(null)
        binding.btnCancel.setOnClickListener(null)

        when (mode) {
            TtsPack.SheetMode.UNSUPPORTED -> {
                binding.tvStatus.text = getString(R.string.tts_pack_unsupported)
                binding.tvBody.text = getString(R.string.tts_pack_message_unsupported)
                binding.btnPrimary.text = getString(R.string.tts_pack_close)
                binding.btnPrimary.setOnClickListener { sheet?.dismiss() }
                // 少见情况：32 位设备上却已经装了包（比如从别处侧载），仍然允许卸掉
                if (TtsPack.isInstalled(activity)) {
                    binding.secondaryRow.visibility = View.VISIBLE
                    binding.btnUninstall.visibility = View.VISIBLE
                    binding.btnUninstall.setOnClickListener { confirmUninstall() }
                }
            }

            TtsPack.SheetMode.NO_MANIFEST -> {
                binding.tvStatus.text = getString(R.string.tts_pack_not_installed)
                binding.tvBody.text = getString(R.string.tts_pack_no_manifest)
                binding.btnPrimary.text = getString(R.string.tts_pack_close)
                binding.btnPrimary.setOnClickListener { sheet?.dismiss() }
            }

            TtsPack.SheetMode.NOT_INSTALLED -> {
                val size = newest?.size?.takeIf { it > 0 }?.let { ApkDownloader.formatSize(it) }
                binding.tvStatus.text = buildString {
                    append(getString(R.string.tts_pack_not_installed))
                    if (size != null) append(" · ").append(size)
                }
                binding.tvBody.text = getString(R.string.tts_pack_sheet_body_none)
                binding.featureBox.visibility = View.VISIBLE
                binding.tvHint.visibility = View.VISIBLE
                binding.btnPrimary.text = getString(R.string.tts_pack_download)
                binding.btnPrimary.setOnClickListener { newest?.let { startDownload(it) } }
            }

            TtsPack.SheetMode.INSTALLED, TtsPack.SheetMode.UPDATE -> {
                val installedName = TtsPack.installedName(activity)
                val isUpdate = mode == TtsPack.SheetMode.UPDATE
                binding.tvStatus.text = getString(R.string.tts_pack_installed, installedName)
                binding.tvBody.text = if (isUpdate) {
                    getString(R.string.tts_pack_sheet_body_update, newest?.versionName.orEmpty())
                } else {
                    getString(R.string.tts_pack_sheet_body_installed, installedName)
                }
                binding.featureBox.visibility = if (isUpdate) View.VISIBLE else View.GONE
                binding.tvHint.visibility = if (isUpdate) View.VISIBLE else View.GONE
                binding.btnPrimary.text = if (isUpdate) {
                    getString(R.string.tts_pack_update, newest?.versionName.orEmpty())
                } else {
                    getString(R.string.tts_pack_test)
                }
                binding.btnPrimary.setOnClickListener {
                    if (isUpdate) newest?.let { startDownload(it) } else testVoice()
                }
                binding.secondaryRow.visibility = View.VISIBLE
                binding.btnUninstall.visibility = View.VISIBLE
                binding.btnUninstall.setOnClickListener { confirmUninstall() }
                if (isUpdate) {
                    binding.btnTest.visibility = View.VISIBLE
                    binding.btnTest.setOnClickListener { testVoice() }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 动作

    private fun testVoice() {
        Tts.refreshEngine()
        Tts.speak(activity, "hello, this is a test") { reason -> toast(reason) }
    }

    private fun confirmUninstall() {
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.tts_pack_confirm_uninstall_title)
            .setMessage(R.string.tts_pack_confirm_uninstall_message)
            .setNegativeButton(R.string.update_cancel, null)
            .setPositiveButton(R.string.tts_pack_uninstall) { _, _ ->
                sheet?.dismiss()
                TtsPack.uninstall(activity)
                onChanged()
            }
            .create()
        dialog.show()
        Glass.applyBlur(dialog.window)
    }

    private fun startDownload(info: TtsPack.Info) {
        if (info.url.isBlank()) {
            toast(getString(R.string.update_no_url))
            return
        }
        val dir = TtsPack.apkDir(activity)
        if (dir == null) {
            toast(getString(R.string.update_no_storage))
            return
        }
        runCatching { dir.listFiles()?.forEach { if (it.isFile) it.delete() } }

        val safeName = info.versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val target = File(dir, "WordDrill-tts-engine-$safeName.apk")

        cancelled = false
        binding.actionBox.visibility = View.GONE
        binding.progressBox.visibility = View.VISIBLE
        binding.progress.setProgressCompat(0, false)
        binding.tvProgress.text = getString(R.string.update_connecting)
        binding.btnCancel.setOnClickListener {
            cancelDownload()
            binding.progressBox.visibility = View.GONE
            binding.actionBox.visibility = View.VISIBLE
            render()
            toast(getString(R.string.update_cancelled))
        }

        val downloader = ApkDownloader(info.url, target)
        this.downloader = downloader
        Thread({
            val result = runCatching {
                downloader.download { percent, done, total ->
                    Bg.post {
                        if (sheet?.isShowing != true) return@post
                        if (percent >= 0) {
                            binding.progress.setProgressCompat(percent, true)
                            binding.tvProgress.text = activity.getString(
                                R.string.update_progress,
                                percent,
                                ApkDownloader.formatSize(done),
                                ApkDownloader.formatSize(total),
                            )
                        } else {
                            binding.tvProgress.text = activity.getString(
                                R.string.update_progress_unknown,
                                ApkDownloader.formatSize(done),
                            )
                        }
                    }
                }
                target
            }
            Bg.post { finishDownload(result, info) }
        }, "worddrill-tts-pack").apply { isDaemon = true }.start()
    }

    private fun finishDownload(result: Result<File>, info: TtsPack.Info) {
        if (cancelled) return
        result.onSuccess { apk ->
            val error = ApkInstaller.verify(
                activity,
                apk,
                info.md5,
                info.versionCode,
                expectedPackage = TtsPack.ENGINE_PACKAGE,
            )
            if (error != null) {
                render()
                showError(getString(R.string.update_apk_invalid_title), error)
                return@onSuccess
            }
            toast(getString(R.string.tts_pack_installing))
            ApkInstaller.install(activity, apk)
            onChanged()
            sheet?.dismiss()
        }.onFailure { error ->
            render()
            showError(
                getString(R.string.update_download_failed_title),
                getString(R.string.update_download_failed, error.message ?: "未知错误"),
            )
        }
    }

    private fun cancelDownload() {
        val current = downloader ?: return
        cancelled = true
        downloader = null
        runCatching { current.cancel() }
    }

    private fun showError(title: String, message: String) {
        runCatching {
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.update_ok, null)
                .create()
            dialog.show()
            Glass.applyBlur(dialog.window)
        }
    }

    private fun getString(id: Int): String = activity.getString(id)

    private fun getString(id: Int, vararg args: Any): String = activity.getString(id, *args)

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        fun open(activity: AppCompatActivity, newest: TtsPack.Info?, onChanged: () -> Unit) {
            TtsPackSheet(activity, newest, onChanged).show()
        }
    }
}