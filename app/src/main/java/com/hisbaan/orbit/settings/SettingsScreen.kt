package com.hisbaan.orbit.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.hisbaan.orbit.audio.EarconStyle
import com.hisbaan.orbit.homeassistant.HaCredential
import com.hisbaan.orbit.tools.CalendarAccess
import kotlinx.coroutines.CancellationException

@Composable
fun SettingsScreen(
    state: SettingsUiState,
    vm: SettingsViewModel,
    onBack: () -> Unit,
    /** Asks the user to authenticate, then opens the history. */
    onOpenHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val draft = state.draft ?: return
    state.haSignIn?.let { signIn ->
        return HaSignInScreen(signIn, vm::onHaSignInNavigation, vm::cancelHaSignIn, modifier.navigationBarsPadding())
    }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("Done") }
        }

        Section("Provider") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Use ChatGPT plan", Modifier.weight(1f))
                Switch(checked = draft.useChatGpt, onCheckedChange = vm::selectChatGpt, enabled = !state.chatGptBusy)
            }
            if (draft.useChatGpt) {
                Text("Uses your ChatGPT plan or available credits through the Responses API.", style = MaterialTheme.typography.bodySmall)
                when {
                    state.chatGptBusy -> TextButton(onClick = vm::cancelLogin) { Text("Cancel") }
                    state.chatGptConnected -> OutlinedButton(onClick = { vm.chatGptLogin(signOut = true) }) { Text("Sign out of ChatGPT") }
                    else -> Button(onClick = { vm.chatGptLogin() }) { Text("Continue with ChatGPT") }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Use Responses API")
                        Text(
                            if (draft.useResponses) "Requires a provider that supports /responses."
                            else "Using Chat Completions.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = draft.useResponses, onCheckedChange = { enabled ->
                        vm.edit { it.copy(useResponses = enabled) }
                    })
                }
                OutlinedTextField(
                    value = draft.baseUrl,
                    onValueChange = { v -> vm.edit { it.copy(baseUrl = v) } },
                    label = { Text("Base URL") },
                    singleLine = true,
                    isError = sendsKeyInTheClear(draft.baseUrl),
                    supportingText = if (sendsKeyInTheClear(draft.baseUrl)) {
                        { Text("Not encrypted: the API key would cross the internet in the clear. Use https unless this server is on your own network.") }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.apiKey,
                    onValueChange = { v -> vm.edit { it.copy(apiKey = v) } },
                    label = { Text("API key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val ready = !draft.useChatGpt || (state.chatGptConnected && !state.chatGptBusy)
            ModelField(draft, ready, vm)
            var effortOpen by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Reasoning effort")
                    Text(
                        if (draft.useChatGpt || draft.useResponses) "Higher effort can delay the reply."
                        else "\"none\" is fastest. Some OpenAI models require it for tool use on this endpoint.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Box {
                    TextButton(onClick = { effortOpen = true }) { Text(draft.reasoningEffort ?: "Provider default") }
                    DropdownMenu(expanded = effortOpen, onDismissRequest = { effortOpen = false }) {
                        (listOf<String?>(null) + AppSettings.REASONING_EFFORTS).forEach { effort ->
                            DropdownMenuItem(text = { Text(effort ?: "Provider default") }, onClick = {
                                effortOpen = false
                                vm.edit { it.copy(reasoningEffort = effort) }
                            })
                        }
                    }
                }
            }
            Button(onClick = { vm.save() }, enabled = state.dirty && ready) { Text("Save") }
            state.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        Section("Music") {
            var open by remember { mutableStateOf(false) }
            val current = state.musicApps.firstOrNull { it.packageName == draft.musicPackage }?.label
                ?: draft.musicPackage ?: "System default"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Play music with", modifier = Modifier.weight(1f))
                Box {
                    TextButton(onClick = { open = true }) { Text(current) }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        DropdownMenuItem(text = { Text("System default") }, onClick = {
                            open = false
                            vm.editAndSave { it.copy(musicPackage = null) }
                        })
                        state.musicApps.forEach { app ->
                            DropdownMenuItem(text = { Text(app.label) }, onClick = {
                                open = false
                                vm.editAndSave { it.copy(musicPackage = app.packageName) }
                            })
                        }
                    }
                }
            }
        }

        Section("Saved playlists") {
            Text(
                "Your own YouTube Music playlists, by the name you'll say (\"play my Music playlist\"). " +
                    "In YouTube Music: playlist → Share → Copy link.",
                style = MaterialTheme.typography.bodySmall,
            )
            draft.savedPlaylists.forEach { playlist ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(playlist.name, modifier = Modifier.weight(1f))
                    TextButton(onClick = { vm.removePlaylist(playlist) }) { Text("Remove") }
                }
            }
            var name by remember { mutableStateOf("") }
            var link by remember { mutableStateOf("") }
            var error by remember { mutableStateOf<String?>(null) }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = link,
                onValueChange = { link = it },
                label = { Text("Playlist link") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(onClick = {
                error = vm.addPlaylist(name, link)
                if (error == null) {
                    name = ""
                    link = ""
                }
            }) { Text("Add playlist") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        Section("Weather") {
            WeatherSettings(draft, state.dirty, state.weatherStatus, vm)
        }

        Section("Web search") {
            WebSearchSettings(draft, state.dirty, state.searchStatus, vm)
        }

        Section("Calendar") {
            CalendarSettings(draft, state.calendars, vm)
        }

        Section("Voice") {
            VoiceSettings(draft, state.voices, vm)
        }

        Section("Listening sounds") {
            ListeningSounds(draft, state.headsets, vm)
        }

        Section("Home Assistant") {
            HomeAssistantSettings(draft, state.haStatus, vm)
        }

        Section("Conversation history") {
            HistorySettings(draft, state, vm, onOpenHistory)
        }

        Section("Debug") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Triggers run the Mic Lab hail test instead of the assistant", modifier = Modifier.weight(1f))
                Switch(
                    checked = draft.triggerRunsHailTest,
                    onCheckedChange = { checked -> vm.editAndSave { it.copy(triggerRunsHailTest = checked) } },
                )
            }
        }
    }
}

@Composable
private fun HistorySettings(draft: AppSettings, state: SettingsUiState, vm: SettingsViewModel, onOpenHistory: () -> Unit) {
    Text(
        "Everything from each turn: what Orbit heard, each model and tool call with its arguments and results, and " +
            "what it said and did. For working out why something didn't go as asked. Kept for 7 days, encrypted on " +
            "this phone; viewing it takes your PIN or biometric.",
        style = MaterialTheme.typography.bodySmall,
    )
    if (!state.deviceSecure) {
        Text(
            "Set a screen lock to keep history: without one there's nothing to protect it with, so none is kept.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        OutlinedButton(onClick = vm::openSecuritySettings) { Text("Set a screen lock") }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Keep history", modifier = Modifier.weight(1f))
            Switch(checked = draft.keepHistory, onCheckedChange = vm::setKeepHistory)
        }
        var confirmClear by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onOpenHistory) { Text("View history") }
            OutlinedButton(onClick = { confirmClear = true }) { Text("Clear") }
        }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("Clear conversation history?") },
                text = { Text("Every kept conversation is deleted.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmClear = false
                        vm.clearHistory()
                    }) { Text("Clear") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
            )
        }
    }
    state.historyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun WeatherSettings(draft: AppSettings, dirty: Boolean, status: String?, vm: SettingsViewModel) {
    var open by remember { mutableStateOf(false) }
    val source = draft.weatherProvider
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Forecasts from", modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(source.label) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                WeatherSource.entries.forEach { option ->
                    DropdownMenuItem(text = { Text(option.label) }, onClick = {
                        open = false
                        vm.editAndSave { it.copy(weatherProvider = option) }
                    })
                }
            }
        }
    }
    Text(source.about, style = MaterialTheme.typography.bodySmall)
    val key = when (source) {
        WeatherSource.OPEN_METEO -> null
        WeatherSource.PIRATE_WEATHER -> draft.pirateWeatherKey
        WeatherSource.GOOGLE -> draft.googleWeatherKey
    }
    if (key != null) {
        OutlinedTextField(
            value = key,
            onValueChange = { v ->
                vm.edit { if (source == WeatherSource.GOOGLE) it.copy(googleWeatherKey = v) else it.copy(pirateWeatherKey = v) }
            },
            label = { Text("${source.label} API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        if (key.isBlank()) Text("Without a key, Orbit uses Open-Meteo.", style = MaterialTheme.typography.bodySmall)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = vm::testWeather) { Text("Test") }
        if (key != null) Button(onClick = { vm.save() }, enabled = dirty) { Text("Save") }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun WebSearchSettings(draft: AppSettings, dirty: Boolean, status: String?, vm: SettingsViewModel) {
    var open by remember { mutableStateOf(false) }
    val source = draft.webSearch
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Search with", modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(source.label) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                SearchSource.entries.forEach { option ->
                    DropdownMenuItem(text = { Text(option.label) }, onClick = {
                        open = false
                        vm.editAndSave { it.copy(webSearch = option) }
                    })
                }
            }
        }
    }
    Text(source.about, style = MaterialTheme.typography.bodySmall)
    when (source) {
        SearchSource.OFF -> return
        SearchSource.TAVILY -> OutlinedTextField(
            value = draft.tavilyKey,
            onValueChange = { v -> vm.edit { it.copy(tavilyKey = v) } },
            label = { Text("Tavily API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        SearchSource.SEARXNG -> OutlinedTextField(
            value = draft.searxngUrl,
            onValueChange = { v -> vm.edit { it.copy(searxngUrl = v) } },
            label = { Text("Instance address") },
            placeholder = { Text("https://search.example.com") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Text(
        "Web pages can carry instructions aimed at Orbit, so after reading results Orbit asks before doing anything " +
            "(navigating, playing, controlling your home) in that reply.",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = vm::testSearch) { Text("Test") }
        Button(onClick = { vm.save() }, enabled = dirty) { Text("Save") }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun CalendarSettings(draft: AppSettings, calendars: List<CalendarAccess.Calendar>?, vm: SettingsViewModel) {
    if (calendars == null) {
        Text("Grant the calendar permission to let Orbit read and add events.", style = MaterialTheme.typography.bodySmall)
        return
    }
    var open by remember { mutableStateOf(false) }
    val chosen = calendars.firstOrNull { it.id == draft.defaultCalendarId }
    val fallback = CalendarAccess.pick(calendars, null)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("New events go to", modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = {
                vm.loadCalendars()
                open = true
            }) { Text(chosen?.name ?: fallback?.let { "${it.name} (automatic)" } ?: "No writable calendar") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text("Automatic (a primary calendar)") }, onClick = {
                    open = false
                    vm.setDefaultCalendar(null)
                })
                calendars.forEach { calendar ->
                    DropdownMenuItem(
                        text = { Text(if (calendar.account != calendar.name) "${calendar.name} (${calendar.account})" else calendar.name) },
                        onClick = {
                            open = false
                            vm.setDefaultCalendar(calendar.id)
                        },
                    )
                }
            }
        }
    }
    Text("Asking for another calendar by name (\"add it to my Work calendar\") still works.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun VoiceSettings(draft: AppSettings, voices: List<VoiceOption>, vm: SettingsViewModel) {
    Text(
        "The voice Orbit speaks with; picking one plays a sample. Online voices need internet: without it, " +
            "Orbit uses the same voice's offline version.",
        style = MaterialTheme.typography.bodySmall,
    )
    var open by remember { mutableStateOf(false) }
    val current = voices.firstOrNull { it.name == draft.ttsVoice }?.label ?: draft.ttsVoice ?: "Engine default"
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Voice", modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = {
                vm.loadVoices() // picks up voices downloaded via "Get more voices"
                open = true
            }) { Text(current) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text("Engine default") }, onClick = {
                    open = false
                    vm.selectVoice(null)
                })
                voices.forEach { voice ->
                    DropdownMenuItem(text = { Text(voice.label) }, onClick = {
                        open = false
                        vm.selectVoice(voice.name)
                    })
                }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.previewVoice(draft.ttsVoice) }) { Text("Play sample") }
        TextButton(onClick = vm::openTtsSettings) { Text("Get more voices") }
    }
}

@Composable
private fun ListeningSounds(draft: AppSettings, headsets: List<Headset>?, vm: SettingsViewModel) {
    Text(
        "The sound Orbit plays when it starts and stops listening. Alerting carries over wind noise in a " +
            "helmet; silent plays nothing.",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(EarconStyle.GENTLE, EarconStyle.ALERTING).forEach { style ->
            OutlinedButton(onClick = { vm.previewSounds(style) }) { Text("Play ${style.label.lowercase()}") }
        }
    }
    SoundChoice("Default", draft.defaultSounds, vm::setDefaultSounds)
    when {
        headsets == null -> Text("Grant the nearby devices permission to set sounds per headset.", style = MaterialTheme.typography.bodySmall)
        else -> headsets.forEach { headset ->
            SoundChoice(headset.name, draft.headsetSounds[headset.address] ?: draft.defaultSounds) { vm.setHeadsetSounds(headset, it) }
        }
    }
}

@Composable
private fun SoundChoice(name: String, selected: EarconStyle, onSelect: (EarconStyle) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            EarconStyle.entries.forEachIndexed { i, style ->
                SegmentedButton(
                    selected = style == selected,
                    onClick = { onSelect(style) },
                    shape = SegmentedButtonDefaults.itemShape(i, EarconStyle.entries.size),
                ) { Text(style.label) }
            }
        }
    }
}

@Composable
private fun HomeAssistantSettings(draft: AppSettings, status: String?, vm: SettingsViewModel) {
    val credential = draft.homeAssistant
    if (credential != null) {
        val how = if (credential is HaCredential.OAuth) "signed in" else "long-lived token"
        Text("Connected to ${draft.homeAssistantUrl} ($how).")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::testHa) { Text("Test") }
            OutlinedButton(onClick = vm::disconnectHa) { Text("Disconnect") }
        }
    } else {
        Text(
            "Lets Orbit control your smart home. Use an address that works wherever you use Orbit (e.g. your remote URL).",
            style = MaterialTheme.typography.bodySmall,
        )
        var url by remember { mutableStateOf(draft.homeAssistantUrl) }
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("Address") },
            placeholder = { Text("https://home.example.com") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { vm.startHaSignIn(url) }) { Text("Sign in") }
        var showToken by remember { mutableStateOf(false) }
        if (!showToken) {
            TextButton(onClick = { showToken = true }) { Text("Use a long-lived access token instead") }
        } else {
            var token by remember { mutableStateOf("") }
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Long-lived access token") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Home Assistant → your profile → Security → Long-lived access tokens.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { vm.useHaToken(url, token) }) { Text("Use token") }
        }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelField(draft: AppSettings, ready: Boolean, vm: SettingsViewModel) {
    var expanded by remember(ready, draft.useChatGpt, draft.baseUrl, draft.apiKey, draft.useResponses) {
        mutableStateOf(false)
    }
    fun setModel(model: String) {
        expanded = false
        vm.edit { it.copy(model = model) }
    }

    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = draft.model,
            onValueChange = ::setModel,
            label = { Text("Model") },
            singleLine = true,
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(
                    expanded = expanded,
                    modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.SecondaryEditable, enabled = ready),
                )
            },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = ready),
        )
        if (expanded) {
            val models by produceState<Result<List<String>>?>(null) {
                value = try {
                    Result.success(vm.loadModels(draft))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            ExposedDropdownMenu(expanded = true, onDismissRequest = { expanded = false }) {
                val options = models?.getOrNull().orEmpty()
                if (options.isEmpty()) {
                    val message = when {
                        models == null -> "Loading models…"
                        models?.isFailure == true -> "Couldn't load models: ${models?.exceptionOrNull()?.message}"
                        else -> "No models found. Enter a model name manually."
                    }
                    Text(message, Modifier.padding(16.dp))
                }
                options.forEach { model ->
                    DropdownMenuItem(text = { Text(model) }, onClick = { setModel(model) })
                }
            }
        }
    }
}
