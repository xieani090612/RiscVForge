package dev.riscvforge.app.mcp

import dev.riscvforge.app.engine.EngineCatalog
import dev.riscvforge.app.engine.RunState
import dev.riscvforge.app.ui.MainViewModel
import org.json.JSONArray
import org.json.JSONObject

/** MCP 工具定义与执行。所有工具经由当前活跃的 MainViewModel 操作模拟器。 */
object McpTools {

    /** 由 RiscVForgeApp.onCreate 注入，供 list_firmware / start_emulation 定位固件目录。 */
    @Volatile var appContext: android.content.Context? = null

    private fun vm(): MainViewModel? = MainViewModel.instance

    private fun filesDir(): java.io.File {
        val ctx = appContext ?: throw IllegalStateException("App 尚未初始化")
        return ctx.filesDir
    }

    private fun text(s: String): JSONObject =
        JSONObject().put("type", "text").put("text", s)

    fun toolsList(): JSONObject {
        val tools = JSONArray()
        fun tool(name: String, desc: String, schema: JSONObject.() -> Unit = {}) {
            tools.put(JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("inputSchema", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().apply(schema))))
        }
        tool("get_status", "查询模拟器当前状态（运行状态、引擎、机型、固件、PID、运行时长）")
        tool("list_engines", "列出支持的引擎及安装状态")
        tool("list_firmware", "列出已导入到 App 私有目录的固件文件")
        tool("start_emulation", "启动模拟。固件必须已导入（见 list_firmware）；画面/音频开关沿用 App 当前配置", {
            put("firmwareName", JSONObject().put("type", "string")
                .put("description", "list_firmware 里的文件名；缺省用当前已选固件"))
            put("machine", JSONObject().put("type", "string")
                .put("description", "机型，如 virt / esp32c3 / esp32s31；缺省用当前值"))
            put("cpu", JSONObject().put("type", "string"))
            put("memoryMb", JSONObject().put("type", "integer"))
            put("smp", JSONObject().put("type", "integer"))
        })
        tool("stop_emulation", "停止模拟")
        tool("get_logs", "读取控制台日志", {
            put("lines", JSONObject().put("type", "integer")
                .put("description", "尾部行数，默认 200，最多 1000"))
        })
        tool("send_console_input", "向固件控制台（stdin/UART）发送一行文本", {
            put("text", JSONObject().put("type", "string").put("description", "要发送的内容"))
        })
        tool("screenshot", "截取当前虚拟屏幕 / VNC 画面，返回 PNG 图片")
        tool("get_display_info", "查询画面通道状态与分辨率")
        return JSONObject().put("tools", tools)
    }

    fun call(name: String, args: JSONObject): JSONObject {
        val vm = vm()
            ?: return JSONObject().put("content", JSONArray()
                .put(text("App 未在运行或尚未初始化，请先打开 RiscVForge")))
        try {
            val result: Any = when (name) {
                "get_status" -> textStatus(vm)
                "list_engines" -> listEngines(vm)
                "list_firmware" -> listFirmware()
                "start_emulation" -> startEmulation(vm, args)
                "stop_emulation" -> {
                    vm.stop()
                    "已请求停止"
                }
                "get_logs" -> {
                    val n = args.optInt("lines", 200).coerceIn(1, 1000)
                    vm.logLines.value.takeLast(n).joinToString("\n").ifBlank { "(无日志)" }
                }
                "send_console_input" -> {
                    val t = args.optString("text", "")
                    if (t.isEmpty()) "text 不能为空"
                    else if (vm.sendConsoleInput(t)) "已发送" else "模拟未在运行"
                }
                "screenshot" -> return screenshot(vm)
                "get_display_info" -> displayInfo(vm)
                else -> return JSONObject()
                    .put("content", JSONArray().put(text("未知工具: $name")))
                    .put("isError", true)
            }
            return JSONObject().put("content", JSONArray().put(text(result.toString())))
        } catch (e: Exception) {
            return JSONObject()
                .put("content", JSONArray().put(text("错误: ${e.message ?: e.javaClass.simpleName}")))
                .put("isError", true)
        }
    }

    private fun textStatus(vm: MainViewModel): String {
        val st = vm.state.value
        val cfg = vm.config.value
        val engine = EngineCatalog.byId(vm.selectedEngineId.value)
        val stateLine = when (st) {
            is RunState.Idle -> "空闲"
            is RunState.Starting -> "启动中"
            is RunState.Running ->
                "运行中 PID=${st.pid} 已运行 ${(System.currentTimeMillis() - st.startedAt) / 1000}s"
            is RunState.Exited -> "已退出 code=${st.code} 用时 ${st.durationMs / 1000}s"
            is RunState.Failed -> "失败: ${st.message}"
        }
        return "状态: $stateLine\n" +
            "引擎: ${engine.displayName}（${if (vm.engineReady.value) "就绪" else "未安装"}）\n" +
            "机型: ${cfg.machine}  架构: ${cfg.arch}\n" +
            "固件: ${cfg.firmwarePath.ifBlank { "(未选)" }}\n" +
            "画面通道: ${if (cfg.vncEnabled) "启用(端口 ${cfg.vncPort})" else "关闭"}  " +
            "已连: ${vm.vncConnected.value}  分辨率: ${vm.vncFrame.value?.let { "${it.width}x${it.height}" } ?: "-"}"
    }

    private fun listEngines(vm: MainViewModel): String =
        EngineCatalog.ALL.joinToString("\n") { e ->
            "${e.id}  ${e.displayName} ${e.version}  " +
                "${if (vm.isEngineInstalled(e.id)) "已安装" else "未安装"}  " +
                "机型: ${e.machines.joinToString(",") { it.id }}"
        }

    private fun listFirmware(): String {
        val dir = java.io.File(filesDir(), "firmware")
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        return if (files.isEmpty()) "(空，先在 App 里导入固件)"
        else files.joinToString("\n") { "${it.name}  ${it.length() / 1024}KB" }
    }

    private fun startEmulation(vm: MainViewModel, args: JSONObject): String {
        val fwName = args.optString("firmwareName", "")
        if (fwName.isNotBlank()) {
            val f = java.io.File(filesDir(), "firmware/$fwName")
            if (!f.exists()) return "固件不存在: $fwName（用 list_firmware 查看）"
            vm.updateConfig { it.copy(firmwarePath = f.absolutePath) }
        }
        vm.updateConfig { c ->
            var n = c
            val machine = args.optString("machine", "")
            if (machine.isNotBlank()) {
                val engine = EngineCatalog.byId(vm.selectedEngineId.value)
                val m = engine.machines.firstOrNull { it.id == machine }
                if (m != null) n = n.copy(machine = m.id, arch = m.arch)
            }
            val cpu = args.optString("cpu", "")
            if (cpu.isNotBlank()) n = n.copy(cpu = cpu)
            val mem = args.optInt("memoryMb", 0)
            if (mem > 0) n = n.copy(memoryMb = mem)
            val smp = args.optInt("smp", 0)
            if (smp > 0) n = n.copy(smp = smp)
            n
        }
        vm.start()
        return "已请求启动（用 get_status / get_logs 跟踪）"
    }

    private fun displayInfo(vm: MainViewModel): String {
        val frame = vm.vncFrame.value
        return "connected=${vm.vncConnected.value} " +
            "frame=${frame?.let { "${it.width}x${it.height}" } ?: "none"}"
    }

    private fun screenshot(vm: MainViewModel): JSONObject {
        val frame = vm.vncFrame.value
            ?: return JSONObject().put("content", JSONArray().put(text("当前没有画面帧")))
        val bmp = android.graphics.Bitmap.createBitmap(
            frame.pixels, frame.width, frame.height, android.graphics.Bitmap.Config.ARGB_8888)
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 80, out)
        val data = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
        return JSONObject().put("content", JSONArray().put(
            JSONObject().put("type", "image")
                .put("data", data)
                .put("mimeType", "image/png")))
    }
}
