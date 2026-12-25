package com.onebitmonochrome.blacksbbox.view.debug

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityDebugRootConsoleBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import org.json.JSONArray
import org.json.JSONObject
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox
import top.niunaijun.blackbox.fake.root.FakeRootManager
import top.niunaijun.blackbox.fake.root.FakeSuInstaller
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Host-side console for the fake-root introspection API.
 *
 * Shows the fake-root toggle for the current profile, lists running guest processes
 * (`<hostPackage>:p<N>`) and sends diagnostics requests through [VirtualRootDebugMailbox] to the
 * in-process agent running inside each guest process.
 */
class DebugRootConsoleActivity : BaseActivity() {

    private val viewBinding: ActivityDebugRootConsoleBinding by inflate()

    private var currentUser: Int = 0
    private var lastReport: String = ""
    private var lastProcesses: List<VirtualRootDebugMailbox.GuestProcess> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        currentUser = intent.getIntExtra(EXTRA_USER_ID, 0)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.debug_console_title, true)
        initFakeRootSwitch()
        initActions()
        refreshProcesses()
    }

    private fun initFakeRootSwitch() {
        val switch = viewBinding.fakeRootSwitch
        switch.isChecked = FakeRootManager.isEnabledForUser(currentUser)
        switch.setOnCheckedChangeListener { _, isChecked ->
            FakeRootManager.setEnabledForUser(currentUser, isChecked)
            toast(R.string.restart_module)
            refreshProcesses()
        }
    }

    private fun initActions() {
        viewBinding.refreshButton.setOnClickListener { refreshProcesses() }
        viewBinding.runDiagnosticsButton.setOnClickListener { runDiagnostics() }
        viewBinding.copyReportButton.setOnClickListener { copyReport() }
    }

    private fun refreshProcesses() {
        val processes = VirtualRootDebugMailbox.listRunningGuestProcesses()
        lastProcesses = processes
        viewBinding.processListText.text = formatProcessList(processes)
        viewBinding.runDiagnosticsButton.isEnabled = processes.isNotEmpty()
    }

    private fun formatProcessList(processes: List<VirtualRootDebugMailbox.GuestProcess>): String {
        val sb = StringBuilder()
        sb.append(getString(R.string.debug_console_processes)).append('\n')
        sb.append("profile user=").append(currentUser)
                .append(" fakeRoot=").append(FakeRootManager.isEnabledForUser(currentUser))
                .append('\n')
        if (processes.isEmpty()) {
            sb.append(getString(R.string.debug_console_no_processes)).append('\n')
        } else {
            for (process in processes) {
                sb.append("pid=").append(process.pid)
                        .append(" bpid=").append(process.bpid)
                        .append(" name=").append(process.processName)
                        .append('\n')
            }
        }
        sb.append('\n').append(buildHostInfo())
        return sb.toString().trimEnd()
    }

    private fun buildHostInfo(): String {
        val sb = StringBuilder()
        sb.append("[").append(getString(R.string.debug_console_host_section)).append("]\n")
        sb.append("version=").append(appVersionName()).append('\n')
        try {
            val helperFile = File(FakeSuInstaller.getHelperScriptPath())
            val binDir = File(helperFile.parentFile, "bin")
            sb.append("helper=").append(helperFile.absolutePath).append('\n')
            sb.append("helper.exists=").append(helperFile.isFile)
                    .append(" size=").append(helperFile.length())
                    .append(" executable=").append(helperFile.canExecute()).append('\n')
            val wrappers = listOf("id", "whoami", "su", "which", "getprop", "magisk", "magiskhide")
            val present = wrappers.filter { File(binDir, it).isFile }
            sb.append("wrappers=").append(present.size).append('/').append(wrappers.size)
                    .append(" [").append(present.joinToString(",")).append("]\n")
        } catch (t: Throwable) {
            sb.append("host.info.error=").append(t).append('\n')
        }
        try {
            sb.append("hostPackage=").append(BlackBoxCore.getHostPkg())
                    .append(" hostUid=").append(BlackBoxCore.getHostUid()).append('\n')
        } catch (_: Throwable) {
        }
        val dir = VirtualRootDebugMailbox.getMailboxDir()
        sb.append("mailbox=").append(dir?.absolutePath ?: "<unavailable>").append('\n')
        if (dir != null && dir.isDirectory) {
            val pending = dir.listFiles()?.count { it.isFile && !it.name.startsWith(".") } ?: 0
            sb.append("mailbox.files=").append(pending).append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun runDiagnostics() {
        refreshProcesses()
        val pids = lastProcesses.map { it.pid }
        if (pids.isEmpty()) {
            viewBinding.reportText.text = getString(R.string.debug_console_no_processes)
            toast(R.string.debug_console_no_processes)
            return
        }
        viewBinding.runDiagnosticsButton.isEnabled = false
        viewBinding.refreshButton.isEnabled = false
        viewBinding.reportText.text = getString(R.string.debug_console_running, pids.size)

        Thread(Runnable {
            val started = System.currentTimeMillis()
            val responses: List<JSONObject>? = try {
                VirtualRootDebugMailbox.queryProcesses(pids, DIAGNOSTICS_TIMEOUT_MS)
            } catch (t: Throwable) {
                null
            }
            val elapsed = System.currentTimeMillis() - started
            runOnUiThread(Runnable {
                if (!isFinishing && !isDestroyed) {
                    viewBinding.runDiagnosticsButton.isEnabled = true
                    viewBinding.refreshButton.isEnabled = true
                    val report = formatReport(pids, responses, elapsed)
                    lastReport = report
                    viewBinding.reportText.text = report
                }
            })
        }, "vr-debug-console").start()
    }

    private fun formatReport(
        pids: List<Int>,
        responses: List<JSONObject>?,
        elapsedMs: Long
    ): String {
        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        sb.append(getString(R.string.debug_console_report_header)).append('\n')
        sb.append("time=").append(now).append(" elapsedMs=").append(elapsedMs).append('\n')
        sb.append("requestedPids=").append(pids.joinToString(",")).append('\n')
        appendHostInfo(sb)
        if (responses == null) {
            sb.append("\nerror: mailbox query failed\n")
            return sb.toString()
        }
        val byPid = HashMap<Int, JSONObject>()
        for (response in responses) {
            byPid[response.optInt("pid", -1)] = response
        }
        sb.append("\n[responses ").append(responses.size).append('/').append(pids.size).append("]\n")
        for (pid in pids) {
            val response = byPid[pid]
            if (response == null) {
                sb.append("\n--- pid ").append(pid).append(" ---\n")
                sb.append(getString(R.string.debug_console_no_response)).append('\n')
                continue
            }
            appendResponse(sb, response)
        }
        return sb.toString()
    }

    private fun appendHostInfo(sb: StringBuilder) {
        sb.append('[').append(getString(R.string.debug_console_host_section)).append("]\n")
        sb.append("version=").append(appVersionName()).append('\n')
        sb.append("profileUser=").append(currentUser)
                .append(" fakeRootEnabledForProfile=")
                .append(FakeRootManager.isEnabledForUser(currentUser)).append('\n')
        try {
            val helperFile = File(FakeSuInstaller.getHelperScriptPath())
            val binDir = File(helperFile.parentFile, "bin")
            sb.append("helper=").append(helperFile.absolutePath)
                    .append(" exists=").append(helperFile.isFile)
                    .append(" size=").append(helperFile.length())
                    .append(" executable=").append(helperFile.canExecute()).append('\n')
            val wrappers = listOf("id", "whoami", "su", "which", "getprop", "magisk", "magiskhide")
            val present = wrappers.filter { File(binDir, it).isFile && File(binDir, it).canExecute() }
            sb.append("wrappers.executable=").append(present.size).append('/').append(wrappers.size)
                    .append(" [").append(present.joinToString(",")).append("]\n")
        } catch (t: Throwable) {
            sb.append("host.info.error=").append(t).append('\n')
        }
    }

    private fun appendResponse(sb: StringBuilder, response: JSONObject) {
        val pid = response.optInt("pid", -1)
        sb.append("\n--- pid ").append(pid).append(" ---\n")
        val error = response.optString("error", "")
        if (error.isNotEmpty()) {
            sb.append("response.error=").append(error).append('\n')
        }
        sb.append("guestPackage=").append(response.optString("guestPackage", ""))
                .append(" guestProcess=").append(response.optString("guestProcess", ""))
                .append(" userId=").append(response.optInt("userId", -1)).append('\n')
        sb.append("fakeRootEnabled=").append(response.optBoolean("fakeRootEnabled", false))
                .append(" fakeRootApplied=").append(response.optBoolean("fakeRootApplied", false))
                .append(" sdkInt=").append(response.optInt("sdkInt", -1)).append('\n')
        sb.append("selfTest: passed=").append(response.optInt("passed", 0))
                .append(" failed=").append(response.optInt("failed", 0)).append('\n')

        val checks = response.optJSONArray("checks") ?: JSONArray()
        for (i in 0 until checks.length()) {
            val check = checks.optJSONObject(i) ?: continue
            val info = check.optBoolean("info", false)
            val status = when {
                info -> "INFO"
                check.optBoolean("pass", false) -> "PASS"
                else -> "FAIL"
            }
            sb.append(status).append(' ').append(check.optString("name", ""))
                    .append(" expected=").append(check.optString("expected", ""))
                    .append(" actual=").append(check.optString("actual", "")).append('\n')
        }

        val snapshot = response.optJSONObject("snapshot")
        if (snapshot != null) {
            sb.append("snapshot:\n")
            val keys = snapshot.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                sb.append("  ").append(key).append('=').append(snapshot.optString(key, "")).append('\n')
            }
        }
        val nativeText = response.optString("native", "")
        if (nativeText.isNotEmpty()) {
            sb.append("native:\n")
            for (line in nativeText.split('\n')) {
                if (line.isNotEmpty()) {
                    sb.append("  ").append(line).append('\n')
                }
            }
        }
    }

    private fun appVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (t: Throwable) {
            ""
        }
    }

    private fun copyReport() {
        val text = if (lastReport.isNotEmpty()) {
            lastReport
        } else {
            val processes = lastProcesses
            buildString {
                append(getString(R.string.debug_console_report_header)).append('\n')
                append(formatProcessList(processes)).append('\n')
            }
        }
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("VirtualRoot Debug Report", text))
            toast(R.string.debug_console_copied)
        } catch (t: Throwable) {
            toast("Copy failed: ${t.message}")
        }
    }

    companion object {
        private const val EXTRA_USER_ID = "userID"
        private const val DIAGNOSTICS_TIMEOUT_MS = 12000L

        fun start(context: Context, userId: Int) {
            val intent = Intent(context, DebugRootConsoleActivity::class.java)
            intent.putExtra(EXTRA_USER_ID, userId)
            context.startActivity(intent)
        }
    }
}
