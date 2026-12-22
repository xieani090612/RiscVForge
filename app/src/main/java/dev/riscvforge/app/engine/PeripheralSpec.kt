package dev.riscvforge.app.engine

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 从 JSON 导入的外设 / 硬件参数集合。 */
data class PeripheralSpec(
    val name: String = "",
    val description: String = "",
    val engines: List<String> = emptyList(),
    val machines: List<String> = emptyList(),
    val args: List<CustomArg> = emptyList(),
)

/**
 * 外设 JSON 解析器。规范见 docs/PERIPHERALS_JSON.md。
 *
 * 顶层字段：
 *   schema      可选，必须为 "riscvforge.peripherals.v1"
 *   name        可选，最多 80 字符
 *   description 可选，最多 500 字符
 *   engines     可选，限制适用引擎 id
 *   machines    可选，限制适用机型
 *   args        必填，1..64 项，每项 {"flag": "-device", "value": "..."}
 */
object PeripheralSpecParser {

    const val SCHEMA = "riscvforge.peripherals.v1"
    const val MAX_FILE_BYTES = 64 * 1024
    const val MAX_ARGS = 64
    const val MAX_TOTAL_ARGS = 128
    const val MAX_FLAG_LEN = 64
    const val MAX_VALUE_LEN = 1024
    const val MAX_NAME_LEN = 80
    const val MAX_DESC_LEN = 500
    const val MAX_LIST_ITEMS = 32

    // -device / --net 等；只允许字母开头的选项名，不接受 -1 之类
    private val flagRegex = Regex("^-{1,2}[A-Za-z][A-Za-z0-9_-]*$")

    fun parse(text: String): PeripheralSpec {
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw IllegalArgumentException("JSON 解析失败：${e.message ?: "格式错误"}")
        }
        val schema = root.optString("schema", SCHEMA)
        require(schema == SCHEMA) { "不支持的 schema：$schema（需要 $SCHEMA）" }

        val name = root.optString("name", "").trim()
        require(name.length <= MAX_NAME_LEN) { "name 超过 $MAX_NAME_LEN 字符" }
        val description = root.optString("description", "").trim()
        require(description.length <= MAX_DESC_LEN) { "description 超过 $MAX_DESC_LEN 字符" }

        val engines = stringList(root, "engines")
        val machines = stringList(root, "machines")

        val argsJson = root.optJSONArray("args") ?: throw IllegalArgumentException("缺少 args 数组")
        require(argsJson.length() in 1..MAX_ARGS) { "args 必须包含 1..$MAX_ARGS 项" }
        val args = ArrayList<CustomArg>(argsJson.length())
        for (i in 0 until argsJson.length()) {
            val item = argsJson.optJSONObject(i)
                ?: throw IllegalArgumentException("args[$i] 必须是对象")
            val flag = item.optString("flag", "").trim()
            val value = item.optString("value", "")
            require(flag.length in 1..MAX_FLAG_LEN) { "args[$i].flag 长度必须在 1..$MAX_FLAG_LEN" }
            require(flagRegex.matches(flag)) { "args[$i].flag 格式非法：$flag（示例：-device）" }
            require(value.length <= MAX_VALUE_LEN) { "args[$i].value 超过 $MAX_VALUE_LEN 字符" }
            require(!value.contains('\u0000') && !value.contains('\n') && !value.contains('\r')) {
                "args[$i].value 不能包含控制字符或换行"
            }
            args += CustomArg(flag, value)
        }
        return PeripheralSpec(name, description, engines, machines, args)
    }

    private fun stringList(root: JSONObject, key: String): List<String> {
        val arr = root.optJSONArray(key) ?: return emptyList()
        require(arr.length() <= MAX_LIST_ITEMS) { "$key 最多 $MAX_LIST_ITEMS 项" }
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            require(s.isNotEmpty()) { "$key[$i] 不能为空" }
            out += s
        }
        return out
    }

    /** 返回不兼容原因；null 表示兼容。 */
    fun compatibilityError(spec: PeripheralSpec, engineId: String, machine: String): String? {
        if (spec.engines.isNotEmpty() && spec.engines.none { it == engineId }) {
            return "此 JSON 仅适用于引擎 ${spec.engines.joinToString(" / ")}，当前引擎是 $engineId"
        }
        if (spec.machines.isNotEmpty() && spec.machines.none { it == machine }) {
            return "此 JSON 仅适用于机型 ${spec.machines.joinToString(" / ")}，当前机型是 $machine"
        }
        return null
    }
}
