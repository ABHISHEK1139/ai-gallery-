package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import com.example.R
import com.example.media.VoiceAvailabilityState
import com.example.search.SearchResultCard
import com.example.ui.SearchUiState

@Composable
fun SearchScreen(
    searchState: SearchUiState,
    distinctPlaces: List<String>,
    onQueryChange: (String, Boolean) -> Unit,
    onApplySuggestion: (String, String) -> Unit,
    onDropFilter: (String) -> Unit,
    onToggleScreenshots: () -> Unit,
    onClearQuery: () -> Unit,
    onRefreshVoiceCapability: () -> Unit,
    onOpenResult: (mediaId: Long, timestampSec: Double?) -> Unit,
    onResumeIndexing: () -> Unit = {},
    libraryCount: Int = -1,
    onAddPhotosClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }

    LaunchedEffect(Unit) { onRefreshVoiceCapability() }

    var isListeningOnDevice by remember { mutableStateOf(false) }
    var voiceFeedbackMessage by remember { mutableStateOf<String?>(null) }
    var activeOnDeviceRecognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            try { activeOnDeviceRecognizer?.destroy() } catch (_: Exception) {}
            activeOnDeviceRecognizer = null
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                voiceFeedbackMessage = null
                onQueryChange(spoken, true)
            } else {
                voiceFeedbackMessage = "Didn't catch any speech — try speaking again or type above."
            }
        }
    }

    fun startOnDeviceRecognition() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            return
        }
        try {
            activeOnDeviceRecognizer?.destroy()
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            activeOnDeviceRecognizer = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListeningOnDevice = true
                    voiceFeedbackMessage = "Listening offline on this phone..."
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isListeningOnDevice = false
                }
                override fun onError(error: Int) {
                    isListeningOnDevice = false
                    voiceFeedbackMessage = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            "No speech detected — tap the mic to try again."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            "Microphone permission is needed for offline voice search."
                        else -> "Offline voice couldn't start — you can type above anytime."
                    }
                    try { recognizer.destroy() } catch (_: Exception) {}
                    if (activeOnDeviceRecognizer === recognizer) activeOnDeviceRecognizer = null
                }
                override fun onResults(results: Bundle?) {
                    isListeningOnDevice = false
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!spoken.isNullOrBlank()) {
                        voiceFeedbackMessage = null
                        onQueryChange(spoken, true)
                    } else {
                        voiceFeedbackMessage = "Didn't catch any speech — try again or type above."
                    }
                    try { recognizer.destroy() } catch (_: Exception) {}
                    if (activeOnDeviceRecognizer === recognizer) activeOnDeviceRecognizer = null
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!partial.isNullOrBlank()) {
                        voiceFeedbackMessage = "Hearing: \"$partial\""
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            isListeningOnDevice = true
            voiceFeedbackMessage = "Listening offline on this phone..."
            recognizer.startListening(intent)
        } catch (_: Exception) {
            isListeningOnDevice = false
            voiceFeedbackMessage = "Could not start offline voice — try typing above."
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startOnDeviceRecognition()
        } else {
            voiceFeedbackMessage = "Microphone permission denied. Typed search works 100% offline."
        }
    }

    val launchVoiceSearch: () -> Unit = {
        if (isListeningOnDevice) {
            try { activeOnDeviceRecognizer?.stopListening() } catch (_: Exception) {}
            isListeningOnDevice = false
            voiceFeedbackMessage = null
        } else if (searchState.voiceCapability.state == VoiceAvailabilityState.ON_DEVICE_READY &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        ) {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                startOnDeviceRecognition()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        } else {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Try: 'didi on a boat' or 'video of bhaiya saying lovely days'")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            try {
                voiceLauncher.launch(intent)
            } catch (_: Exception) {
                voiceFeedbackMessage = "Voice recognizer could not open — type above instead."
                onRefreshVoiceCapability()
            }
        }
    }

    var expandedBurstMediaId by remember { mutableStateOf<Long?>(null) }

    val voiceEnabled = searchState.voiceCapability.state != VoiceAvailabilityState.UNAVAILABLE
    val showBottomVoiceCta = searchState.query.isBlank()

    Box(modifier = modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = 8.dp,
                bottom = if (showBottomVoiceCta) 84.dp else 16.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxSize()
                .testTag("search_results_grid")
        ) {
            // 1. Search Input Bar (Always editable — inline mic + clear so results are 100% unobstructed)
            item(span = { GridItemSpan(2) }) {
                OutlinedTextField(
                    value = searchState.query,
                    onValueChange = { onQueryChange(it, false) },
                    placeholder = { Text("Ask: \"didi on a boat\" or \"night\"...") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = "Search"
                        )
                    },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (searchState.query.isNotEmpty()) {
                                IconButton(
                                    onClick = onClearQuery,
                                    modifier = Modifier.testTag("clear_search_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = stringResource(R.string.cd_clear_query)
                                    )
                                }
                            }
                            if (voiceEnabled && !showBottomVoiceCta) {
                                IconButton(
                                    onClick = launchVoiceSearch,
                                    modifier = Modifier.testTag("inline_voice_search_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Mic,
                                        contentDescription = stringResource(R.string.cd_voice_search),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("search_query_input")
                )
            }

            if (searchState.isSearching || isListeningOnDevice) {
                item(span = { GridItemSpan(2) }) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            voiceFeedbackMessage?.let { msg ->
                item(span = { GridItemSpan(2) }) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            // 2. Starter Chips when query is empty
            if (searchState.query.isBlank()) {
                item(span = { GridItemSpan(2) }) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Try searching naturally in English or Hinglish",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val starters = buildList {
                            add("Night Memories" to "night")
                            distinctPlaces.firstOrNull()?.let { add(it to it) }
                            add("Spoken Videos" to "video")
                            add("Didi / Sister" to "didi")
                            add("Bhaiya / Brother" to "bhaiya")
                            add("Boat Moments" to "boat")
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(starters.size) { idx ->
                                val (label, q) = starters[idx]
                                AssistChip(
                                    onClick = { onQueryChange(q, false) },
                                    label = { Text(label) },
                                    modifier = Modifier.testTag("starter_chip_$idx")
                                )
                            }
                        }
                        if (searchState.voiceCapability.state == VoiceAvailabilityState.UNAVAILABLE) {
                            Text(
                                text = "Voice search unavailable on this device — type above.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // 3. Editable suggestions ("Did you mean ...?") & Removable Active Filters
            val resp = searchState.response
            if (resp != null) {
                val parsed = resp.parsedQuery
                if (parsed.suggestions.isNotEmpty()) {
                    item(span = { GridItemSpan(2) }) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            items(parsed.suggestions.size) { idx ->
                                val sug = parsed.suggestions[idx]
                                AssistChip(
                                    onClick = { onApplySuggestion(sug.originalToken, sug.suggestedText) },
                                    label = { Text("Did you mean ${sug.suggestedText}?") },
                                    modifier = Modifier.testTag("suggestion_chip_$idx")
                                )
                            }
                        }
                    }
                }

                // Active filter pills + Hide Screenshots toggle
                item(span = { GridItemSpan(2) }) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(parsed.personSlots.size) { idx ->
                            val slot = parsed.personSlots[idx]
                            val key = "person:${slot.matchedPersonIds.sorted().joinToString(",")}"
                            InputChip(
                                selected = true,
                                onClick = { onDropFilter(key) },
                                label = { Text(slot.label) },
                                leadingIcon = { Icon(Icons.Filled.Person, null, Modifier.size(16.dp)) },
                                trailingIcon = { Icon(Icons.Filled.Close, "Remove person filter", Modifier.size(16.dp)) }
                            )
                        }
                        parsed.placeFilter?.let { place ->
                            item {
                                InputChip(
                                    selected = true,
                                    onClick = { onDropFilter("place:${place.lowercase()}") },
                                    label = { Text(place) },
                                    leadingIcon = { Icon(Icons.Filled.LocationOn, null, Modifier.size(16.dp)) },
                                    trailingIcon = { Icon(Icons.Filled.Close, "Remove place filter", Modifier.size(16.dp)) }
                                )
                            }
                        }
                        parsed.solarLabel?.let { solar ->
                            item {
                                InputChip(
                                    selected = true,
                                    onClick = { onDropFilter("solar") },
                                    label = { Text(solar) },
                                    leadingIcon = { Icon(Icons.Filled.NightsStay, null, Modifier.size(16.dp)) },
                                    trailingIcon = { Icon(Icons.Filled.Close, "Remove lighting filter", Modifier.size(16.dp)) }
                                )
                            }
                        }
                        item {
                            FilterChip(
                                selected = !searchState.includeScreenshots,
                                onClick = onToggleScreenshots,
                                label = {
                                    Text(if (searchState.includeScreenshots) "Screenshots included" else "Hide screenshots")
                                },
                                leadingIcon = { Icon(Icons.Filled.FilterAlt, null, Modifier.size(16.dp)) },
                                modifier = Modifier.testTag("toggle_screenshots_chip")
                            )
                        }
                    }
                }

                // 4. Smart Partial Banner OR Weak/Empty Suggestion Card
                if (resp.partialBanner != null) {
                    item(span = { GridItemSpan(2) }) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = resp.partialBanner,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }

                if (resp.results.isEmpty()) {
                    item(span = { GridItemSpan(2) }) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                if (libraryCount == 0) {
                                    Text(
                                        text = "Your gallery is empty.",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = "Add a gallery folder (like DCIM or Camera) or pick photos first to search them offline.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    Button(onClick = onAddPhotosClick) {
                                        Text("Add Photos or Folder")
                                    }
                                } else {
                                    Text(
                                        text = "No matching memories found with all filters.",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = "We don't fill results with unrelated photos. Try loosening a filter or check pending items.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (resp.pendingIndexCount > 0) {
                                        Spacer(Modifier.height(10.dp))
                                        Button(onClick = onResumeIndexing) {
                                            Text("Resume Organizing (${resp.pendingIndexCount} left)")
                                        }
                                    }
                                }
                                if (resp.weakRemovalSuggestions.isNotEmpty()) {
                                    Spacer(Modifier.height(10.dp))
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(resp.weakRemovalSuggestions.size) { idx ->
                                            val (key, label) = resp.weakRemovalSuggestions[idx]
                                            AssistChip(
                                                onClick = { onDropFilter(key) },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 5. Ranked Results with Separate Seen vs. Heard Evidence
                items(resp.results, key = { it.timelineItem.copy.mobileUri }) { card ->
                    SearchResultItemCard(
                        card = card,
                        imageLoader = videoImageLoader,
                        burstExpanded = expandedBurstMediaId == card.timelineItem.item?.id,
                        onToggleBurst = {
                            val id = card.timelineItem.item?.id
                            expandedBurstMediaId = if (expandedBurstMediaId == id) null else id
                        },
                        onOpen = {
                            card.timelineItem.item?.id?.let { id ->
                                onOpenResult(id, card.bestTimestampSec)
                            }
                        }
                    )
                }

                // 6. Pending Count Footer
                if (resp.pendingIndexCount > 0) {
                    item(span = { GridItemSpan(2) }) {
                        Text(
                            text = "${resp.pendingIndexCount} newer items are still waiting for smart analysis.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp)
                        )
                    }
                }
            }
        }

        // Thumb-zone 56dp labeled Voice Search button shown on empty search home (never blocks results!)
        if (showBottomVoiceCta) {
            Button(
                onClick = launchVoiceSearch,
                enabled = voiceEnabled,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp, start = 20.dp, end = 20.dp)
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("voice_search_button")
            ) {
                Icon(
                    imageVector = if (voiceEnabled) Icons.Filled.Mic else Icons.Filled.MicOff,
                    contentDescription = stringResource(R.string.cd_voice_search)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = when {
                        isListeningOnDevice -> "Listening Offline — Tap to Stop"
                        voiceEnabled -> "Tap to Speak Search"
                        else -> "Voice Unavailable — Type Above"
                    },
                    style = MaterialTheme.typography.titleSmall
                )
            }
        }
    }
}

@Composable
private fun SearchResultItemCard(
    card: SearchResultCard,
    imageLoader: ImageLoader,
    burstExpanded: Boolean,
    onToggleBurst: () -> Unit,
    onOpen: () -> Unit
) {
    val item = card.timelineItem.item
    val isVideo = item?.mediaType == "video"
    val confidencePct = card.evidence.matchConfidencePct
    // Keep footer super clean: skip verbose "Smart match (76%)" because the compact % pill sits cleanly on the photo!
    val descriptiveSnippet = card.evidence.matchedVisualOrNote
        ?.takeUnless { it.startsWith("Smart match", ignoreCase = true) }
    val hasFooterContent = !card.evidence.heardQuote.isNullOrBlank() ||
        card.evidence.seenPeopleLabels.isNotEmpty() ||
        !card.evidence.matchedPlace.isNullOrBlank() ||
        !descriptiveSnippet.isNullOrBlank() ||
        (burstExpanded && card.burstSiblings.isNotEmpty())

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .testTag("search_result_${item?.id ?: 0}")
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(Uri.parse(card.timelineItem.copy.mobileUri))
                        .crossfade(true)
                        .build(),
                    imageLoader = imageLoader,
                    contentDescription = card.timelineItem.copy.displayName.ifBlank { "Search result" },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Compact translucent match confidence pill overlaid on corner (takes zero extra height!)
                if (confidencePct != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.58f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                    ) {
                        Text(
                            text = "$confidencePct%",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                if (isVideo) {
                    Surface(
                        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.70f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = "Jump to video moment",
                                tint = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = formatDurationSec(card.bestTimestampSec ?: item?.durationSec ?: 0.0),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.inverseOnSurface
                            )
                        }
                    }
                }
                if (card.burstCount > 1) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .clickable(onClick = onToggleBurst)
                    ) {
                        Text(
                            text = "+${card.burstCount - 1}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            if (hasFooterContent) {
                Column(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    // Separate HEARD evidence line (never attributes speaker without independent proof!)
                    if (!card.evidence.heardQuote.isNullOrBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.RecordVoiceOver,
                                contentDescription = "Heard in video",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            val timeText = card.evidence.heardAtSec?.let { " · ${formatDurationSec(it)}" }.orEmpty()
                            Text(
                                text = "\"${card.evidence.heardQuote}\"$timeText",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    // Compact single-line people + place summary
                    val peopleAndPlace = buildList {
                        if (card.evidence.seenPeopleLabels.isNotEmpty()) {
                            add(card.evidence.seenPeopleLabels.joinToString(", "))
                        }
                        card.evidence.matchedPlace?.let { add(it) }
                    }.joinToString(" · ")
                    if (peopleAndPlace.isNotBlank()) {
                        Text(
                            text = peopleAndPlace,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // Meaningful visual/OCR/note snippet
                    if (!descriptiveSnippet.isNullOrBlank()) {
                        Text(
                            text = descriptiveSnippet,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (burstExpanded && card.burstSiblings.isNotEmpty()) {
                        Text(
                            text = "+${card.burstSiblings.size} similar shots",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
        }
    }
}
