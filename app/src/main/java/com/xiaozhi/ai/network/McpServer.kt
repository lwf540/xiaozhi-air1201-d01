package com.xiaozhi.ai.network

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 设备侧 MCP 服务端（对齐 ESP32 main/mcp_server.cc 的 JSON-RPC 实现）。
 *
 * 服务端通过 WebSocket 发来 {"type":"mcp","payload":{jsonrpc...}}，本类负责
 * initialize / tools/list / tools/call 三种方法，并把结果 payload 交回
 * WebSocketManager 以同样的 {"type":"mcp","payload":{...}} 格式回复。
 *
 * 工具的实际动作由 ViewModel 注入的 executor 完成，避免把 UI/闹钟/音频状态
 * 直接耦合进协议层。
 */
class McpServer(private val executor: (String, JsonObject) -> String) {

    companion object {
        private const val TAG = "McpServer"
        const val PROTOCOL_VERSION = "2024-11-05"
    }

    private val gson = Gson()

    data class Prop(
        val name: String,
        val type: String,               // "string" / "integer" / "boolean"
        val description: String,
        val defaultValue: Any? = null,
        val min: Int? = null,
        val max: Int? = null
    )

    data class ToolSpec(
        val name: String,
        val description: String,
        val properties: List<Prop> = emptyList(),
        val required: List<String> = emptyList()
    )

    /** 与 ESP32 最后一版完全一致的定制工具清单（描述文字决定模型是否调用，务必保持语义）。 */
    private val tools = listOf(
        ToolSpec(
            name = "self.hanzi.show",
            description = "在屏幕中间用米字格一笔一笔演示汉字的笔顺（离线字库，不需要联网）。\n" +
                "当用户问某个字怎么写、笔顺是什么、想学写字时调用它。\n" +
                "Args:\n  `text`: 要演示的字，例如 \"家\"。多个字会同时并排显示在同一页，最多 9 个。\n" +
                "Return:\n  是否开始演示，以及这些字各有几笔。",
            properties = listOf(Prop("text", "string", "要演示的汉字，最多 9 个")),
            required = listOf("text")
        ),
        ToolSpec(
            name = "self.alarm.set",
            description = "在设备上设一个闹钟或提醒，到点会响铃并在对话区显示提示。用户说「几点叫我」「提醒我……」「设个闹钟」时调用。\n" +
                "如果用户说的是具体时刻（如「七点半」「19:00」），先用 self.alarm.now 查一下设备当前时间，再换算成 24 小时制填入 time。\n" +
                "如果用户说的是相对时间（如「十分钟后」「半小时以后」），不要自己算时刻，直接把分钟数填进 minutes。\n" +
                "闹钟支持按星期重复，用户说「每个工作日」「每周一三五」「周末」时，把规则填进 repeat。\n" +
                "Args:\n  `time`: 24 小时制时刻 \"HH:MM\"。用 minutes 时可传空字符串。\n" +
                "  `label`: 提醒名字，用用户的原话，两到六个字。\n" +
                "  `repeat`: \"once\" 单次；\"daily\" 每天；\"weekdays\" 工作日；\"weekends\" 周末；\n" +
                "    自定义星期用 1~7 表示周一~周日，例如 \"1,3,5\"、\"1-5\"、\"6,7\"。\n" +
                "  `minutes`: 可选相对分钟数（1~720），大于 0 时忽略 time 且只响一次。\n" +
                "Return:\n  设置结果；失败时说明原因。",
            properties = listOf(
                Prop("time", "string", "24 小时制 HH:MM", ""),
                Prop("label", "string", "提醒名字", ""),
                Prop("repeat", "string", "重复规则", "once"),
                Prop("minutes", "integer", "相对分钟数 1~720", 0, 0, 720)
            )
        ),
        ToolSpec(
            name = "self.alarm.list",
            description = "列出设备上当前已经设置的闹钟。用户问「我设了几个闹钟」「都有什么提醒」时调用。\n" +
                "Return:\n  每个闹钟的编号、时间、名字、重复规则。",
        ),
        ToolSpec(
            name = "self.alarm.cancel",
            description = "删除设备上已经设好的闹钟（删掉以后不会再响）。用户说「把闹钟取消」「删掉七点半那个闹钟」时调用。\n" +
                "只让正在响的铃声停下来，用 self.alarm.stop，不要调用这个工具。\n" +
                "如果不确定编号，先调用 self.alarm.list。\n" +
                "Args:\n  `id`: 要取消的闹钟编号；传 0 表示取消全部。\n" +
                "Return:\n  取消结果。",
            properties = listOf(Prop("id", "integer", "闹钟编号，0 表示全部", 0, 0, 999))
        ),
        ToolSpec(
            name = "self.alarm.stop",
            description = "立刻停止正在响的闹钟铃声，但保留闹钟本身。\n" +
                "用户说「别叫了」「停下」「安静」「我知道了」「关掉闹钟声音」时调用——他们想安静，不是想删掉闹钟。\n" +
                "Return:\n  是否停下来了。",
        ),
        ToolSpec(
            name = "self.alarm.now",
            description = "查询设备当前的本地时间和日期，以及闹钟是否正在响。设置闹钟前、或用户问「现在几点」时调用。\n" +
                "Return:\n  形如「现在是 21:05，11月15日 星期日。」",
        )
    )

    /**
     * 解析服务端 MCP payload，返回需要回复的 payload 字符串。
     * 通知类消息（notifications/* 或无 id）返回 null，不回复。
     */
    fun handle(rawPayload: String): String? {
        return try {
            val json = gson.fromJson(rawPayload, JsonObject::class.java)
            val version = json.get("jsonrpc")?.asString
            if (version != "2.0") {
                Log.w(TAG, "无效 JSON-RPC 版本: $version")
                return null
            }
            val idElement = json.get("id") ?: return null
            val method = json.get("method")?.asString ?: return null
            if (method.startsWith("notifications")) return null
            val params = json.getAsJsonObject("params")
            Log.d(TAG, "MCP 请求 method=$method id=$idElement")

            when (method) {
                "initialize" -> replyResult(idElement, initializeResult())
                "tools/list" -> replyResult(idElement, toolsListResult())
                "tools/call" -> {
                    val name = params?.get("name")?.asString
                    if (name.isNullOrBlank()) {
                        replyError(idElement, -32602, "Missing tool name")
                    } else {
                        val arguments = params?.getAsJsonObject("arguments") ?: JsonObject()
                        val text = try {
                            executor(name, arguments)
                        } catch (e: Exception) {
                            Log.e(TAG, "工具执行失败: $name", e)
                            "工具执行失败：${e.message}"
                        }
                        replyResult(idElement, toolResult(text))
                    }
                }
                else -> replyError(idElement, -32601, "Method not implemented: $method")
            }
        } catch (e: Exception) {
            Log.e(TAG, "解析 MCP 消息失败", e)
            null
        }
    }

    private fun replyResult(id: com.google.gson.JsonElement, result: JsonObject): String {
        val out = JsonObject()
        out.addProperty("jsonrpc", "2.0")
        out.add("id", id)
        out.add("result", result)
        return gson.toJson(out)
    }

    private fun replyError(id: com.google.gson.JsonElement, code: Int, message: String): String {
        val out = JsonObject()
        out.addProperty("jsonrpc", "2.0")
        out.add("id", id)
        out.add("error", JsonObject().apply {
            addProperty("code", code)
            addProperty("message", message)
        })
        return gson.toJson(out)
    }

    private fun initializeResult(): JsonObject = JsonObject().apply {
        addProperty("protocolVersion", PROTOCOL_VERSION)
        add("capabilities", JsonObject().apply { add("tools", JsonObject()) })
        add("serverInfo", JsonObject().apply {
            addProperty("name", "AIR1201-D01")
            addProperty("version", "2.0.0")
        })
    }

    private fun toolsListResult(): JsonObject = JsonObject().apply {
        val arr = JsonArray()
        tools.forEach { tool ->
            arr.add(JsonObject().apply {
                addProperty("name", tool.name)
                addProperty("description", tool.description)
                val schema = JsonObject().apply { addProperty("type", "object") }
                val props = JsonObject()
                tool.properties.forEach { p ->
                    props.add(p.name, JsonObject().apply {
                        addProperty("type", p.type)
                        addProperty("description", p.description)
                        p.defaultValue?.let { d ->
                            when (d) {
                                is String -> addProperty("default", d)
                                is Int -> addProperty("default", d)
                                is Boolean -> addProperty("default", d)
                            }
                        }
                        p.min?.let { addProperty("minimum", it) }
                        p.max?.let { addProperty("maximum", it) }
                    })
                }
                schema.add("properties", props)
                if (tool.required.isNotEmpty()) {
                    val req = JsonArray()
                    tool.required.forEach { req.add(it) }
                    schema.add("required", req)
                }
                add("inputSchema", schema)
            })
        }
        add("tools", arr)
    }

    private fun toolResult(text: String): JsonObject = JsonObject().apply {
        add("content", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", text)
            })
        })
        addProperty("isError", false)
    }
}
