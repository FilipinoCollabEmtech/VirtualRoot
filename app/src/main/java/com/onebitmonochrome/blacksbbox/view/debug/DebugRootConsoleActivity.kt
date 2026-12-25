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
import top.niunaijun.blackbox.fake.control.ControlConfig
import top.niunaijun.blackbox.fake.control.ControlServer
import top.niunaijun.blackbox.fake.control.VirtualRootGuests
import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Host-side console for the VirtualRoot control surface.
 *
 * Shows and edits the control API configuration (enabled / read-only / allow memory writes),
 * displays the HTTP + socket endpoints and the generated token (copy / rotate), lists guest
 * packages together with their real host-readable data and external directories, and runs
 * in-process diagnostics against every running guest process through [VirtualRootDebugMailbox].
 */
class DebugRootConsoleActivity : BaseActivity() {

    private val viewBinding: ActivityDebugRootConsoleBinding by inflate()

    private var currentUser: Int = 0
    private var lastReport: String = ""
    private var lastProcesses: List<VirtualRootDebugMailbox.GuestProcess> = emptyList()
    private var updatingSwitches = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        currentUser = intent.getIntExtra(EXTRA_USER_ID, 0)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.debug_console_title, true)

        // Make sure the control server is running with the persisted config.
        try {
            if (!ControlServer.isStarted()) {
                ControlServer.start(applicationContext)
            }
        } catch (_: Throwable) {
        }

        initSwitches()
        initActions()
        refreshAll()
    }

    private fun initSwitches() {
        viewBinding.controlEnabledSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            updateConfig { it.enabled = isChecked }
        }
        viewBinding.controlReadonlySwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            updateConfig { it.readOnly = isChecked }
        }
        viewBinding.controlMemwriteSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            updateConfig { it.allowMemoryWrite = isChecked }
        }
    }

    private inline fun updateConfig(change: (ControlConfig) -> Unit) {
        try {
            val next = ControlServer.getConfig().copy()
            change(next)
            ControlConfig.save(next)
            ControlServer.applyConfig(next)
        } catch (t: Throwable) {
            toast("Config update failed: ${t.message}")
        }
        refreshStatus()
    }

    private fun initActions() {
        viewBinding.refreshButton.setOnClickListener { refreshAll() }
        viewBinding.runDiagnosticsButton.setOnClickListener { runDiagnostics() }
        viewBinding.copyReportButton.setOnClickListener { copyReport() }
        viewBinding.copyEndpointButton.setOnClickListener { copyToClipboard("VirtualRoot endpoint", endpointText()) }
        viewBinding.copyTokenButton.setOnClickListener {
            copyToClipboard("VirtualRoot token", ControlServer.getConfig().token)
        }
        viewBinding.rotateTokenButton.setOnClickListener {
            try {
                val next = ControlServer.getConfig().copy()
                next.token = ControlConfig.randomToken()
                ControlConfig.save(next)
                ControlServer.applyConfig(next)
                toast(R.string.debug_console_token_rotated)
            } catch (t: Throwable) {
                toast("Rotate failed: ${t.message}")
            }
            refreshStatus()
        }
    }

    private fun endpointText(): String {
        val c = ControlServer.getConfig()
        return "http://${c.bind}:${c.port}"
    }

    private fun refreshAll() {
        try {
            ControlServer.reload()
        } catch (_: Throwable) {
        }
        refreshStatus()
        refreshProcesses()
    }

    private fun refreshStatus() {
        val c = ControlServer.getConfig()
        val status = ControlServer.statusJson()
        updatingSwitches = true
        try {
            viewBinding.controlEnabledSwitch.isChecked = c.enabled
            viewBinding.controlReadonlySwitch.isChecked = c.readOnly
            viewBinding.controlMemwriteSwitch.isChecked = c.allowMemoryWrite
            viewBinding.controlMemwriteSwitch.isEnabled = !c.readOnly
        } finally {
            updatingSwitches = false
        }
        val sb = StringBuilder()
        sb.append("[").append(getString(R.string.debug_console_control_section)).append("]\n")
        sb.append("version=").append(appVersionName())
                .append(" apiVersion=").append(top.niunaijun.blackbox.fake.control.ControlApi.API_VERSION)
                .append('\n')
        sb.append("http=").append(endpointText())
                .append(" running=").append(status.optBoolean("httpRunning", false))
                .append('\n')
        val httpError = status.optString("httpError", "")
        if (httpError.isNotEmpty()) {
            sb.append("http.error=").append(httpError).append('\n')
        }
        sb.append("socket=").append(status.optString("socketName", ""))
                .append(" running=").append(status.optBoolean("socketRunning", false))
                .append('\n')
        val socketError = status.optString("socketError", "")
        if (socketError.isNotEmpty()) {
            sb.append("socket.error=").append(socketError).append('\n')
        }
        sb.append("readOnly=").append(c.readOnly)
                .append(" allowMemoryWrite=").append(c.allowMemoryWrite)
                .append(" effectiveMemoryWrite=").append(!c.readOnly && c.allowMemoryWrite)
                .append('\n')
        sb.append("token=").append(c.token).append('\n')
        sb.append("adbForward=").append("adb forward tcp:").append(c.port).append(" tcp:").append(c.port).append('\n')
        sb.append("configFile=").append(status.optString("configFile", "")).append('\n')
        sb.append("logFile=").append(status.optString("logFile", "")).append('\n')
        sb.append("transfersDir=").append(ControlConfig.getTransfersDir()?.absolutePath ?: "").append('\n')
        viewBinding.controlStatusText.text = sb.toString().trimEnd()
    }

    private fun refreshProcesses() {
        val processes = VirtualRootDebugMailbox.listRunningGuestProcesses()
        lastProcesses = processes
        val registry = try {
            VirtualRootGuests.list(currentUser)
        } catch (t: Throwable) {
            null
        }
        viewBinding.processListText.text = formatRegistry(registry, processes)
        viewBinding.runDiagnosticsButton.isEnabled = processes.isNotEmpty()
    }

    private fun formatRegistry(registry: JSONObject?, processes: List<VirtualRootDebugMailbox.GuestProcess>): String {
        val sb = StringBuilder()
        sb.append(getString(R.string.debug_console_processes)).append('\n')
        sb.append("profileUser=").append(currentUser).append('\n')
        if (registry == null) {
            sb.append("error: guest registry unavailable\n")
        } else {
            val host = registry.optJSONObject("host")
            if (host != null) {
                sb.append("virtualRoot=").append(host.optString("virtualRoot", "")).append('\n')
                sb.append("externalRoot=").append(host.optString("externalVirtualRoot", "")).append('\n')
                sb.append("externalAlias=").append(host.optString("aliasExternal", "")).append('\n')
            }
            val guests = registry.optJSONArray("guests") ?: JSONArray()
            if (guests.length() == 0) {
                sb.append(getString(R.string.debug_console_no_processes)).append('\n')
            }
            for (i in 0 until guests.length()) {
                val g = guests.optJSONObject(i) ?: continue
                sb.append('\n').append(g.optString("package", "")).append("  [")
                        .append(g.optString("state", "stopped")).append("]")
                        .append("  ").append(g.optString("label", "")).append('\n')
                sb.append("  data=").append(g.optString("dataRoot", "")).append('\n')
                sb.append("  externalData=").append(g.optString("externalDataRoot", "")).append('\n')
                sb.append("  apk=").append(g.optString("apkPath", ""))
                        .append("  exists=").append(g.optBoolean("apkExists", false)).append('\n')
                val procs = g.optJSONArray("processes") ?: JSONArray()
                for (j in 0 until procs.length()) {
                    val p = procs.optJSONObject(j) ?: continue
                    sb.append("  proc pid=").append(p.optInt("pid", -1))
                            .append(" bpid=").append(p.optInt("bpid", -1))
                            .append(" process=").append(p.optString("guestProcess", ""))
                            .append(" source=").append(p.optString("source", ""))
                            .append('\n')
                    val cmdline = p.optString("cmdline", "")
                    if (cmdline.isNotEmpty()) {
                        sb.append("    cmdline=").append(cmdline).append('\n')
                    }
                }
            }
            val procArray = registry.optJSONArray("processes") ?: JSONArray()
            sb.append("\nmapped guest processes: ").append(procArray.length())
            if (processes.isNotEmpty()) {
                sb.append("  (ActivityManager: ").append(processes.size).append(')')
            }
            sb.append('\n')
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
        sb.append("version=").append(appVersionName()).append('\n')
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

    private fun appendResponse(sb: StringBuilder, response: JSONObject) {
        val pid = response.optInt("pid", -1)
        sb.append("\n--- pid ").append(pid).append(" ---\n")
        val error = response.optString("error", "")
        if (error.isNotEmpty()) {
            sb.append("response.error=").append(error).append('\n')
        }
        sb.append("guestPackage=").append(response.optString("guestPackage", ""))
                .append(" guestProcess=").append(response.optString("guestProcess", ""))
                .append(" userId=").append(response.optInt("userId", -1))
                .append(" bpid=").append(response.optInt("bpid", -1)).append('\n')
        sb.append("uid=").append(response.optInt("uid", -1))
                .append(" sdkInt=").append(response.optInt("sdkInt", -1))
                .append(" protocol=").append(response.optInt("protocol", -1)).append('\n')
        val dataRoot = response.optString("dataRoot", "")
        if (dataRoot.isNotEmpty()) {
            sb.append("dataRoot=").append(dataRoot).append('\n')
        }
        val externalDataRoot = response.optString("externalDataRoot", "")
        if (externalDataRoot.isNotEmpty()) {
            sb.append("externalDataRoot=").append(externalDataRoot).append('\n')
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
            val status = viewBinding.controlStatusText.text.toString()
            val list = viewBinding.processListText.text.toString()
            buildString {
                append(getString(R.string.debug_console_report_header)).append('\n')
                append(status).append('\n').append(list).append('\n')
            }
        }
        copyToClipboard("VirtualRoot Debug Report", text)
    }

    private fun copyToClipboard(label: String, text: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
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
