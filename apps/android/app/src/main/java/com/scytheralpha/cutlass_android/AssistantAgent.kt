package com.scytheralpha.cutlass_android

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import uniffi.cutlass_ffi_bindings.EditorInterface

data class ToolStep(
    val name: String,
    val ok: Boolean,
    val detail: String,
)

data class AssistantMessage(
    val id: Long,
    val role: String, // "user", "assistant", "error"
    val text: String,
    val steps: List<ToolStep> = emptyList(),
)

/**
 * OpenAI-compatible tool-calling assistant wired directly to Framecut's real
 * Android `EditorModel` + Rust `EditorInterface`.
 *
 * Security guardrails:
 * - No redirects (`instanceFollowRedirects = false`) so Authorization headers never leak across origins.
 * - Response size capped at 2 MB to avoid OOM from hostile endpoints.
 * - Strict turn limit (6) and tool-call limit per turn (8).
 * - All upstream errors & exceptions run through `AssistantSecurity.redactSecrets`.
 */
object AssistantAgent {
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 90_000
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val MAX_TURNS = 6
    private const val MAX_CALLS_PER_TURN = 8

    private const val BASE_SYSTEM_PROMPT = """You are Framecut AI, a concise video editing assistant inside the Android editor.
Always inspect the project with inspect_project first before referencing clip IDs or timings.
All timeline times and durations are in MICROSECONDS (1 second = 1000000).
Make minimal, reversible edits and summarize exactly what changed so the user can Undo if desired.
Never invent clip IDs, filter IDs, or effect IDs — use only values returned by inspect_project.
If a tool returns an error or refused notice, explain it clearly and stop rather than looping."""

    private const val SHORT_FORM_REEL_SKILL = """
ACTIVE SKILL: Short-form reel (full peak-edit vertical cut, inspired by OpenFilm film + sound workflows)
- NEVER split a clip into equal math thirds (duration / 3) and NEVER delete the only clip on main.
- Inspect the timeline first with inspect_project.
- Make a COMPLETE edit, not just 2 splits:
  1. Switch to 9:16 vertical ratio (set_ratio "9:16") unless told otherwise.
  2. Tighten pacing with trim_clip / split_clip and subtle speed shifts (e.g. 1.05x–1.15x on energetic beats).
  3. Add a crisp 2–5 word hook title at 0 us via add_text.
  4. Apply 1 tasteful filter from inspect_project.sample_filters via pick_filter (never invent IDs).
  5. Trigger auto_captions when the user wants captions/subtitles on spoken clips.
- Summarize every edit clearly in plain bullets so the user can tweak or Undo."""

    data class RunResult(
        val reply: String,
        val steps: List<ToolStep>,
        val appliedEdits: Boolean,
        val isError: Boolean = false,
    )

    suspend fun run(
        model: EditorModel,
        config: AssistantConfig,
        apiKey: String,
        history: List<AssistantMessage>,
        userPrompt: String,
    ): RunResult {
        val keyErr = AssistantSecurity.validateKey(apiKey)
        if (keyErr != null) return RunResult(keyErr, emptyList(), false, isError = true)
        val urlErr = AssistantSecurity.validateEndpoint(config.endpoint)
        if (urlErr != null) return RunResult(urlErr, emptyList(), false, isError = true)

        val cleanKey = apiKey.trim()
        val systemText = if (config.reelSkill) {
            BASE_SYSTEM_PROMPT + "\n" + SHORT_FORM_REEL_SKILL
        } else {
            BASE_SYSTEM_PROMPT
        }

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemText))
            // Keep the last 8 conversational turns to bound prompt tokens on free tiers.
            history.filter { it.role == "user" || it.role == "assistant" }.takeLast(8).forEach { msg ->
                put(JSONObject().put("role", msg.role).put("content", msg.text))
            }
            put(JSONObject().put("role", "user").put("content", userPrompt))
        }
        val tools = toolDefinitions()
        val steps = mutableListOf<ToolStep>()
        var appliedEdits = false

        for (turn in 0 until MAX_TURNS) {
            val payload = JSONObject()
                .put("model", config.model.trim())
                .put("messages", messages)
                .put("tools", tools)
                .put("tool_choice", "auto")
                .toString()

            val response = withContext(Dispatchers.IO) {
                postJson(config.endpoint.trim(), cleanKey, payload)
            }
            if (response.isFailure) {
                val safeMsg = AssistantSecurity.redactSecrets(
                    response.exceptionOrNull()?.message ?: "Request failed.",
                    cleanKey,
                )
                return RunResult(safeMsg, steps, appliedEdits, isError = true)
            }

            val parsed = runCatching { JSONObject(response.getOrThrow()) }.getOrElse {
                return RunResult("Model returned invalid JSON.", steps, appliedEdits, isError = true)
            }
            if (parsed.has("error")) {
                val rawErr = parsed.opt("error")?.toString() ?: "Provider error"
                return RunResult(
                    AssistantSecurity.redactSecrets(rawErr.take(400), cleanKey),
                    steps,
                    appliedEdits,
                    isError = true,
                )
            }

            val choices = parsed.optJSONArray("choices")
            val message = choices?.optJSONObject(0)?.optJSONObject("message")
                ?: return RunResult("Model returned an empty response.", steps, appliedEdits, isError = true)

            val toolCalls = message.optJSONArray("tool_calls")
            if (toolCalls == null || toolCalls.length() == 0) {
                val content = message.optString("content", "").trim()
                val finalReply = if (content.isNotEmpty()) {
                    AssistantSecurity.redactSecrets(content, cleanKey)
                } else if (steps.isNotEmpty()) {
                    "Done. Applied ${steps.count { it.ok }} step(s)."
                } else {
                    "No reply returned."
                }
                return RunResult(finalReply, steps, appliedEdits, isError = false)
            }

            // Append the assistant tool-call turn verbatim before returning tool results.
            messages.put(message)

            val callCount = minOf(toolCalls.length(), MAX_CALLS_PER_TURN)
            for (i in 0 until callCount) {
                val call = toolCalls.optJSONObject(i) ?: continue
                val callId = call.optString("id", "call_${turn}_$i")
                val fn = call.optJSONObject("function") ?: continue
                val name = fn.optString("name", "")
                val argsRaw = fn.optString("arguments", "{}")
                val args = runCatching { JSONObject(argsRaw.ifBlank { "{}" }) }.getOrElse { JSONObject() }

                val exec = executeTool(model, name, args)
                steps.add(ToolStep(name = name, ok = exec.ok, detail = exec.summary))
                if (exec.mutated) appliedEdits = true

                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", callId)
                        .put("content", exec.payload),
                )
            }
            if (toolCalls.length() > MAX_CALLS_PER_TURN) {
                return RunResult(
                    "Stopped after reaching the $MAX_CALLS_PER_TURN tool-calls-per-turn safety limit.",
                    steps,
                    appliedEdits,
                    isError = false,
                )
            }
        }

        return RunResult(
            "Stopped after $MAX_TURNS turns to prevent runaway API calls. Review the steps above or ask for the next edit.",
            steps,
            appliedEdits,
            isError = false,
        )
    }

    private fun postJson(endpoint: String, apiKey: String, body: String): Result<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            conn.outputStream.use { out ->
                out.write(body.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readLimitedUtf8(it) }.orEmpty()
            if (code !in 200..299) {
                val snippet = AssistantSecurity.redactSecrets(text.take(360), apiKey)
                val hint = when {
                    code == 401 || code == 403 -> " (check or rotate your API key)"
                    code == 429 -> " (rate limited — wait a bit and retry)"
                    code in 300..399 -> " (redirect blocked to protect your API key)"
                    else -> ""
                }
                return Result.failure(IllegalStateException("Provider answered HTTP $code$hint: $snippet"))
            }
            Result.success(text)
        } catch (exc: Exception) {
            Result.failure(
                IllegalStateException(
                    AssistantSecurity.redactSecrets(exc.message ?: exc.javaClass.simpleName, apiKey),
                ),
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun readLimitedUtf8(stream: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > MAX_RESPONSE_BYTES) {
                throw IllegalStateException("Response exceeded 2 MB safety limit.")
            }
            out.write(buf, 0, read)
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private data class ToolExec(
        val ok: Boolean,
        val mutated: Boolean,
        val summary: String,
        val payload: String,
    )

    private suspend fun executeTool(model: EditorModel, name: String, args: JSONObject): ToolExec =
        withContext(Dispatchers.Main) {
            when (name) {
                "inspect_project" -> {
                    val lanesArr = JSONArray()
                    model.lanes.forEach { lane ->
                        val clipsArr = JSONArray()
                        lane.clips.forEach { clip ->
                            clipsArr.put(
                                JSONObject()
                                    .put("id", clip.id)
                                    .put("name", clip.name)
                                    .put("start_us", clip.startUs)
                                    .put("duration_us", clip.durationUs)
                                    .put("end_us", clip.startUs + clip.durationUs)
                                    .put("speed", clip.speed)
                                    .put("volume", clip.volume),
                            )
                        }
                        lanesArr.put(
                            JSONObject()
                                .put("id", lane.id)
                                .put("kind", lane.kind.name)
                                .put("main", lane.main)
                                .put("muted", lane.muted)
                                .put("clips", clipsArr),
                        )
                    }
                    val ratiosArr = JSONArray().apply {
                        model.ratios.forEach { r ->
                            put(JSONObject().put("ratio", r.ratio).put("label", r.label).put("chosen", r.chosen))
                        }
                    }
                    val filtersArr = JSONArray().apply {
                        model.filters.take(24).forEach { f ->
                            put(JSONObject().put("id", f.id).put("name", f.name))
                        }
                    }
                    val effectsArr = JSONArray().apply {
                        model.effects.take(24).forEach { e ->
                            put(JSONObject().put("id", e.id).put("name", e.name))
                        }
                    }
                    val snapshot = JSONObject()
                        .put("duration_us", model.durationUs)
                        .put("playhead_us", model.playheadUs)
                        .put("canvas_aspect", model.canvasAspect)
                        .put("selected_clip", model.selectedClip ?: JSONObject.NULL)
                        .put("lanes", lanesArr)
                        .put("ratios", ratiosArr)
                        .put("sample_filters", filtersArr)
                        .put("sample_effects", effectsArr)
                    ToolExec(true, false, "Read ${model.lanes.sumOf { it.clips.size }} clip(s)", snapshot.toString())
                }

                "seek_playhead" -> {
                    val at = args.optLong("time_us", -1L).coerceAtLeast(0L)
                    model.seek(at)
                    ToolExec(true, false, "Seek ${formatSec(at)}", jsonOk("playhead_us" to at))
                }

                "select_clip" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    if (clipId.isEmpty()) return@withContext errExec("Missing clip_id")
                    model.selectedClip = clipId
                    ToolExec(true, false, "Select $clipId", jsonOk("selected_clip" to clipId))
                }

                "split_clip" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    val atUs = args.optLong("at_us", -1L)
                    if (clipId.isEmpty() || atUs < 0L) return@withContext errExec("Need clip_id and at_us >= 0")
                    val res = runEditorEdit(model) { it.split(clipId, atUs) }
                    if (res.ok) {
                        ToolExec(true, true, "Split @ ${formatSec(atUs)}", jsonOk("new_clip_id" to res.value))
                    } else {
                        errExec(res.error ?: "Split refused")
                    }
                }

                "trim_clip" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    val startEdge = args.optBoolean("start_edge", true)
                    val timeUs = args.optLong("time_us", -1L)
                    if (clipId.isEmpty() || timeUs < 0L) return@withContext errExec("Need clip_id and time_us >= 0")
                    val playhead = model.playheadUs
                    val res = runEditorEdit(model) { it.trim(clipId, startEdge, timeUs, 0L, playhead) }
                    if (res.ok) {
                        val edgeLabel = if (startEdge) "start" else "end"
                        ToolExec(true, true, "Trim $edgeLabel → ${formatSec(timeUs)}", jsonOk("landed_us" to res.value))
                    } else {
                        errExec(res.error ?: "Trim refused")
                    }
                }

                "delete_clip" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    if (clipId.isEmpty()) return@withContext errExec("Missing clip_id")
                    val res = runEditorEdit(model) { it.remove(clipId) }
                    if (res.ok) {
                        if (model.selectedClip == clipId) model.selectedClip = null
                        ToolExec(true, true, "Deleted clip", jsonOk("deleted" to clipId))
                    } else {
                        errExec(res.error ?: "Delete refused")
                    }
                }

                "duplicate_clip" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    if (clipId.isEmpty()) return@withContext errExec("Missing clip_id")
                    val res = runEditorEdit(model) { it.duplicate(clipId) }
                    if (res.ok) {
                        ToolExec(true, true, "Duplicated clip", jsonOk("new_clip_id" to res.value))
                    } else {
                        errExec(res.error ?: "Duplicate refused")
                    }
                }

                "set_speed" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    val speed = args.optDouble("speed", 1.0).coerceIn(0.25, 4.0)
                    if (clipId.isEmpty()) return@withContext errExec("Missing clip_id")
                    val res = runEditorEdit(model) { it.setSpeed(clipId, speed) }
                    if (res.ok) {
                        ToolExec(true, true, "Speed ${"%.2f".format(speed)}x", jsonOk("speed" to speed))
                    } else {
                        errExec(res.error ?: "Speed refused")
                    }
                }

                "set_volume" -> {
                    val clipId = args.optString("clip_id", "").trim()
                    val volume = args.optDouble("volume", 1.0).coerceIn(0.0, 2.0)
                    if (clipId.isEmpty()) return@withContext errExec("Missing clip_id")
                    val res = runEditorEdit(model) { it.setVolume(clipId, volume) }
                    if (res.ok) {
                        ToolExec(true, true, "Volume ${(volume * 100).toInt()}%", jsonOk("volume" to volume))
                    } else {
                        errExec(res.error ?: "Volume refused")
                    }
                }

                "set_ratio" -> {
                    val ratio = args.optString("ratio", "").trim()
                    if (ratio.isEmpty()) return@withContext errExec("Missing ratio")
                    val res = runEditorEdit(model) { it.setRatio(ratio) }
                    if (res.ok) {
                        ToolExec(true, true, "Ratio $ratio", jsonOk("ratio" to ratio))
                    } else {
                        errExec(res.error ?: "Ratio refused")
                    }
                }

                "add_text" -> {
                    val content = args.optString("content", "").trim()
                    val atUs = args.optLong("at_us", model.playheadUs).coerceAtLeast(0L)
                    if (content.isEmpty()) return@withContext errExec("Missing text content")
                    val face = model.fonts.firstOrNull()?.name ?: ""
                    val res = runEditorEdit(model) { it.typeText(null, content, face, atUs) }
                    if (res.ok) {
                        val addedId = res.value as? String
                        if (addedId != null) model.selectedClip = addedId
                        ToolExec(true, true, "Added text \"${content.take(18)}\"", jsonOk("clip_id" to (addedId ?: "")))
                    } else {
                        errExec(res.error ?: "Add text refused")
                    }
                }

                "pick_filter" -> {
                    val filterId = args.optString("filter_id", "").trim()
                    val clipId = args.optString("clip_id", "").trim()
                    val atUs = args.optLong("at_us", model.playheadUs).coerceAtLeast(0L)
                    val res = if (clipId.isNotEmpty()) {
                        runEditorEdit(model) { it.setClipFilter(clipId, filterId) }
                    } else if (filterId.isNotEmpty()) {
                        runEditorEdit(model) { it.addFilter(filterId, atUs) }
                    } else {
                        return@withContext errExec("Provide filter_id or clip_id")
                    }
                    if (res.ok) {
                        ToolExec(true, true, "Filter ${filterId.ifEmpty { "none" }}", jsonOk("filter" to filterId))
                    } else {
                        errExec(res.error ?: "Filter refused")
                    }
                }

                "add_effect" -> {
                    val effectId = args.optString("effect_id", "").trim()
                    val atUs = args.optLong("at_us", model.playheadUs).coerceAtLeast(0L)
                    if (effectId.isEmpty()) return@withContext errExec("Missing effect_id")
                    val res = runEditorEdit(model) { it.addEffect(effectId, atUs) }
                    if (res.ok) {
                        ToolExec(true, true, "Effect $effectId", jsonOk("effect_id" to effectId))
                    } else {
                        errExec(res.error ?: "Effect refused")
                    }
                }

                "auto_captions" -> {
                    model.captions()
                    ToolExec(
                        true,
                        true,
                        "Started on-device captions",
                        jsonOk("status" to "triggered_on_device_captions"),
                    )
                }

                "undo" -> {
                    val res = runEditorEdit(model) { it.undo() }
                    if (res.ok) ToolExec(true, true, "Undo", jsonOk("undone" to true))
                    else errExec(res.error ?: "Nothing to undo")
                }

                "redo" -> {
                    val res = runEditorEdit(model) { it.redo() }
                    if (res.ok) ToolExec(true, true, "Redo", jsonOk("redone" to true))
                    else errExec(res.error ?: "Nothing to redo")
                }

                else -> errExec("Unknown tool: $name")
            }
        }

    private data class EditOutcome(val ok: Boolean, val value: Any?, val error: String?)

    private suspend fun <T> runEditorEdit(model: EditorModel, change: (EditorInterface) -> T): EditOutcome {
        val prevNotice = model.notice
        val done = CompletableDeferred<EditOutcome>()
        var succeeded = false
        var captured: Any? = null
        model.editThen(change) { out ->
            succeeded = true
            captured = out
        }
        model.afterEdits {
            if (!done.isCompleted) {
                val err = if (!succeeded) {
                    val latest = model.notice
                    if (latest != null && latest != prevNotice) latest.text else "Edit was refused by the editor"
                } else {
                    null
                }
                done.complete(EditOutcome(succeeded, captured, err))
            }
        }
        return withTimeoutOrNull(10_000L) { done.await() }
            ?: EditOutcome(false, null, "Editor timed out applying edit")
    }

    private fun jsonOk(vararg pairs: Pair<String, Any?>): String = JSONObject().apply {
        put("ok", true)
        for ((k, v) in pairs) put(k, v ?: JSONObject.NULL)
    }.toString()

    private fun errExec(message: String): ToolExec = ToolExec(
        ok = false,
        mutated = false,
        summary = message.take(40),
        payload = JSONObject().put("ok", false).put("error", message).toString(),
    )

    private fun formatSec(us: Long): String = "${"%.2f".format(us / 1_000_000.0)}s"

    private fun toolDefinitions(): JSONArray = JSONArray().apply {
        put(tool("inspect_project", "Read the open project's duration, playhead, lanes, clips (IDs & microsecond timings), ratios, and sample filters/effects.", JSONObject()))
        put(
            tool(
                "seek_playhead",
                "Move the playhead to time_us (microseconds).",
                props("time_us" to prop("integer", "Position in microseconds (1s = 1000000)")),
                listOf("time_us"),
            ),
        )
        put(
            tool(
                "select_clip",
                "Select a clip by ID.",
                props("clip_id" to prop("string", "Clip ID from inspect_project")),
                listOf("clip_id"),
            ),
        )
        put(
            tool(
                "split_clip",
                "Split a clip at at_us (timeline microseconds).",
                props(
                    "clip_id" to prop("string", "Clip ID from inspect_project"),
                    "at_us" to prop("integer", "Timeline split position in microseconds"),
                ),
                listOf("clip_id", "at_us"),
            ),
        )
        put(
            tool(
                "trim_clip",
                "Trim the start or end edge of a clip to time_us (microseconds).",
                props(
                    "clip_id" to prop("string", "Clip ID"),
                    "start_edge" to prop("boolean", "true trims the start edge, false trims the end edge"),
                    "time_us" to prop("integer", "Target edge time in microseconds"),
                ),
                listOf("clip_id", "start_edge", "time_us"),
            ),
        )
        put(
            tool(
                "delete_clip",
                "Remove a clip from the timeline.",
                props("clip_id" to prop("string", "Clip ID")),
                listOf("clip_id"),
            ),
        )
        put(
            tool(
                "duplicate_clip",
                "Duplicate a clip.",
                props("clip_id" to prop("string", "Clip ID")),
                listOf("clip_id"),
            ),
        )
        put(
            tool(
                "set_speed",
                "Set a clip's playback speed (0.25 to 4.0).",
                props(
                    "clip_id" to prop("string", "Clip ID"),
                    "speed" to prop("number", "Playback speed multiplier"),
                ),
                listOf("clip_id", "speed"),
            ),
        )
        put(
            tool(
                "set_volume",
                "Set a clip's linear volume (0.0 muted to 2.0 boosted, 1.0 normal).",
                props(
                    "clip_id" to prop("string", "Clip ID"),
                    "volume" to prop("number", "Linear gain"),
                ),
                listOf("clip_id", "volume"),
            ),
        )
        put(
            tool(
                "set_ratio",
                "Change canvas aspect ratio (use values from inspect_project.ratios, e.g. 9:16, 16:9, 1:1).",
                props("ratio" to prop("string", "Aspect ratio string")),
                listOf("ratio"),
            ),
        )
        put(
            tool(
                "add_text",
                "Add a text/title overlay at at_us (microseconds).",
                props(
                    "content" to prop("string", "Title text to display"),
                    "at_us" to prop("integer", "Start time in microseconds"),
                ),
                listOf("content"),
            ),
        )
        put(
            tool(
                "pick_filter",
                "Apply a filter ID from inspect_project.sample_filters to a clip or as a filter layer.",
                props(
                    "filter_id" to prop("string", "Filter ID (empty clears clip filter)"),
                    "clip_id" to prop("string", "Optional clip ID"),
                    "at_us" to prop("integer", "Optional layer start in microseconds"),
                ),
                listOf("filter_id"),
            ),
        )
        put(
            tool(
                "add_effect",
                "Add an effect ID from inspect_project.sample_effects at at_us (microseconds).",
                props(
                    "effect_id" to prop("string", "Effect ID"),
                    "at_us" to prop("integer", "Start time in microseconds"),
                ),
                listOf("effect_id"),
            ),
        )
        put(tool("auto_captions", "Trigger Framecut's on-device speech-to-captions generator on the project.", JSONObject()))
        put(tool("undo", "Undo the last edit step.", JSONObject()))
        put(tool("redo", "Redo the last undone edit step.", JSONObject()))
    }

    private fun tool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description)
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", JSONArray(required)),
                ),
        )

    private fun props(vararg entries: Pair<String, JSONObject>): JSONObject = JSONObject().apply {
        for ((k, v) in entries) put(k, v)
    }

    private fun prop(type: String, description: String): JSONObject = JSONObject()
        .put("type", type)
        .put("description", description)
}
