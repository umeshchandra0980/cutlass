package com.scytheralpha.cutlass_android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * BYOK AI Editing Assistant sheet.
 *
 * Keys are encrypted with Android Keystore AES-256-GCM and never embedded in the APK.
 * All tool calls run against the real open `EditorModel`.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AssistantSheet(model: EditorModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { AssistantSecurity.Store(context) }
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var config by remember { mutableStateOf(store.loadConfig()) }
    var hasKey by remember { mutableStateOf(store.hasKey()) }
    var showSettings by remember { mutableStateOf(!hasKey) }

    // Editable settings form state.
    var urlDraft by remember { mutableStateOf(config.endpoint) }
    var modelDraft by remember { mutableStateOf(config.model) }
    var keyDraft by remember { mutableStateOf("") }
    var reelDraft by remember { mutableStateOf(config.reelSkill) }
    var settingsMessage by remember { mutableStateOf<String?>(null) }
    var settingsError by remember { mutableStateOf(false) }

    // Chat state.
    val messages = remember { mutableStateListOf<AssistantMessage>() }
    var nextId by remember { mutableLongStateOf(1L) }
    var prompt by remember { mutableStateOf("") }
    var runningJob by remember { mutableStateOf<Job?>(null) }
    var canUndo by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    LaunchedEffect(messages.size) {
        scroll.animateScrollTo(scroll.maxValue)
    }

    fun send(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || runningJob != null) return
        val apiKey = store.loadKey()
        if (apiKey.isNullOrEmpty()) {
            settingsError = true
            settingsMessage = "Add and save your API key first."
            showSettings = true
            return
        }
        prompt = ""
        val snapshot = messages.toList()
        messages.add(AssistantMessage(nextId++, "user", clean))
        runningJob = scope.launch {
            try {
                val res = AssistantAgent.run(model, config, apiKey, snapshot, clean)
                if (res.appliedEdits) canUndo = true
                messages.add(
                    AssistantMessage(
                        id = nextId++,
                        role = if (res.isError) "error" else "assistant",
                        text = res.reply,
                        steps = res.steps,
                    ),
                )
            } finally {
                runningJob = null
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            runningJob?.cancel()
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = Palette.panel,
        contentColor = Palette.text,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 380.dp, max = 640.dp)
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
        ) {
            // Header
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "AI Assistant",
                        color = Palette.text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                    )
                    if (config.reelSkill) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Reel skill",
                            color = Palette.accentInk,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Palette.accent)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        settingsMessage = null
                        showSettings = !showSettings
                    }) {
                        Text(
                            if (showSettings) "Chat" else "Key & Model",
                            color = Palette.accent,
                            fontSize = 13.sp,
                        )
                    }
                    TextButton(onClick = {
                        runningJob?.cancel()
                        onDismiss()
                    }) {
                        Text("Close", color = Palette.muted, fontSize = 13.sp)
                    }
                }
            }

            if (showSettings) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "Bring your own key (BYOK). Stored encrypted on this phone via Android Keystore — never hardcoded in the app.",
                        color = Palette.muted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PresetChip("FreeAI (BYOK)") {
                            urlDraft = AssistantSecurity.FREEAI_URL
                            modelDraft = AssistantSecurity.FREEAI_MODEL
                            settingsMessage = "FreeAI preset selected. Paste your own token below."
                            settingsError = false
                        }
                        PresetChip("OpenRouter") {
                            urlDraft = AssistantSecurity.OPENROUTER_URL
                            modelDraft = AssistantSecurity.OPENROUTER_MODEL
                            settingsMessage = null
                        }
                        PresetChip("OpenAI") {
                            urlDraft = AssistantSecurity.OPENAI_URL
                            modelDraft = AssistantSecurity.OPENAI_MODEL
                            settingsMessage = null
                        }
                    }

                    if (AssistantSecurity.isFreeAiEndpoint(urlDraft)) {
                        Text(
                            "Privacy warning: FreeAI is ad-supported and free-tier providers may train on your prompts/clip names. Avoid sending private footage details.",
                            color = Color(0xFFFFC15E),
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x28FFC15E))
                                .border(1.dp, Color(0x55FFC15E), RoundedCornerShape(8.dp))
                                .padding(10.dp),
                        )
                    }

                    val fieldColors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Palette.text,
                        unfocusedTextColor = Palette.text,
                        focusedBorderColor = Palette.accent,
                        unfocusedBorderColor = Palette.raised,
                        focusedLabelColor = Palette.accent,
                        unfocusedLabelColor = Palette.muted,
                        cursorColor = Palette.accent,
                    )

                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        label = { Text("HTTPS Chat Completions URL") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = modelDraft,
                        onValueChange = { modelDraft = it },
                        label = { Text("Model ID") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = keyDraft,
                        onValueChange = { keyDraft = it },
                        label = {
                            Text(if (hasKey) "API Key (saved — paste to replace)" else "API Key")
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.tools)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text("Short-form reel skill", color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text("9:16 vertical cuts, hook pacing, titles & captions", color = Palette.muted, fontSize = 11.sp)
                        }
                        Switch(
                            checked = reelDraft,
                            onCheckedChange = { reelDraft = it },
                            colors = SwitchDefaults.colors(checkedTrackColor = Palette.accent),
                        )
                    }

                    settingsMessage?.let { msg ->
                        Text(
                            msg,
                            color = if (settingsError) Color(0xFFFF7A7A) else Color(0xFF7BE09C),
                            fontSize = 12.sp,
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.button)
                                .clickable {
                                    val newCfg = AssistantConfig(
                                        endpoint = urlDraft.trim(),
                                        model = modelDraft.trim(),
                                        reelSkill = reelDraft,
                                    )
                                    val cfgErr = store.saveConfig(newCfg)
                                    if (cfgErr != null) {
                                        settingsError = true
                                        settingsMessage = cfgErr
                                        return@clickable
                                    }
                                    if (keyDraft.isNotEmpty()) {
                                        val keyErr = store.saveKey(keyDraft)
                                        if (keyErr != null) {
                                            settingsError = true
                                            settingsMessage = keyErr
                                            return@clickable
                                        }
                                        keyDraft = ""
                                    } else if (!store.hasKey()) {
                                        settingsError = true
                                        settingsMessage = "Paste your API key to start editing."
                                        return@clickable
                                    }
                                    config = store.loadConfig()
                                    hasKey = store.hasKey()
                                    settingsError = false
                                    settingsMessage = "Saved securely."
                                    showSettings = false
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Save & Open Chat", color = Palette.buttonInk, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        }
                        if (hasKey) {
                            Box(
                                Modifier
                                    .height(42.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Palette.raised)
                                    .clickable {
                                        store.clearKey()
                                        hasKey = false
                                        keyDraft = ""
                                        settingsError = false
                                        settingsMessage = "Saved key deleted from this phone."
                                    }
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("Clear Key", color = Palette.text, fontSize = 13.sp)
                            }
                        }
                    }
                }
            } else {
                // Chat view
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (messages.isEmpty()) {
                        Text(
                            "Connected to ${config.model} · asks the real timeline tools (split, trim, ratio, speed, filters, text, captions, undo).",
                            color = Palette.muted,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                        Spacer(Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StarterChip("Inspect my timeline") { send(it) }
                            StarterChip("Make this a 9:16 reel") { send(it) }
                            StarterChip("Add a hook title at 0s") { send(it) }
                            StarterChip("Generate captions") { send(it) }
                        }
                    }
                    messages.forEach { msg ->
                        ChatBubble(msg)
                    }
                    if (runningJob != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            CircularProgressIndicator(
                                color = Palette.accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                            )
                            Text("Thinking & editing timeline...", color = Palette.muted, fontSize = 12.sp)
                        }
                    }
                }

                if (canUndo && runningJob == null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Text(
                            "Undo last edit",
                            color = Palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Palette.tools)
                                .clickable { model.undo() }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Palette.text,
                    unfocusedTextColor = Palette.text,
                    focusedBorderColor = Palette.accent,
                    unfocusedBorderColor = Palette.raised,
                    cursorColor = Palette.accent,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        placeholder = { Text("Ask to cut, resize, add title...", color = Palette.muted, fontSize = 14.sp) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.weight(1f),
                    )
                    if (runningJob != null) {
                        Box(
                            Modifier
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.raised)
                                .clickable { runningJob?.cancel() }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Stop", color = Palette.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                    } else {
                        Box(
                            Modifier
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.button)
                                .clickable { send(prompt) }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Send", color = Palette.buttonInk, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PresetChip(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = Palette.text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(CircleShape)
            .background(Palette.raised)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

@Composable
private fun StarterChip(label: String, onClick: (String) -> Unit) {
    Text(
        label,
        color = Palette.text,
        fontSize = 12.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.tools)
            .border(1.dp, Palette.raised, RoundedCornerShape(8.dp))
            .clickable { onClick(label) }
            .padding(horizontal = 10.dp, vertical = 7.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatBubble(msg: AssistantMessage) {
    val isUser = msg.role == "user"
    val isError = msg.role == "error"
    val bg = when {
        isUser -> Palette.raised
        isError -> Color(0x33FF5E5E)
        else -> Palette.tools
    }
    val textColor = if (isError) Color(0xFFFF9A9A) else Palette.text
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = if (isUser) 36.dp else 0.dp, end = if (isUser) 0.dp else 18.dp),
    ) {
        if (msg.steps.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(bottom = 5.dp),
            ) {
                msg.steps.forEach { step ->
                    Text(
                        "${if (step.ok) "✓" else "✕"} ${step.name}: ${step.detail}",
                        color = if (step.ok) Color(0xFF9BE7B5) else Color(0xFFFF9A9A),
                        fontSize = 10.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Palette.editor)
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
        }
        Text(
            msg.text,
            color = textColor,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .padding(10.dp),
        )
    }
}
