package com.example.ui.screens

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.data.db.TimelineMediaItem
import com.example.search.ParsedQuery
import com.example.search.SearchMatchCard
import com.example.ui.GalleryViewModel
import com.example.ui.components.VoiceAlternateTranscriptStrip
import com.example.ui.theme.LocalGallerySemanticColors
import java.util.Locale

private val EXAMPLE_QUERIES = listOf(
    "Mom at the beach",
    "Wo thand mai chicken",
    "Videos mentioning birthday",
    "Me with my sister on bike",
    "Screenshots",
    "Sunset photos in 2024"
)

@Composable
fun SearchScreen(
    viewModel: GalleryViewModel,
    onOpenViewer: (List<TimelineMediaItem>, Int, Double?) -> Unit,
    onOpenPcSync: () -> Unit,
    voiceAlternates: List<String> = emptyList(),
    onDismissVoiceAlternates: () -> Unit = {},
    onOpenVoiceSearch: (() -> Unit)? = null
) {
    val query by viewModel.searchQuery.collectAsStateWithLifecycle()
    val response by viewModel.searchResponse.collectAsStateWithLifecycle()
    val isSearching by viewModel.isSearching.collectAsStateWithLifecycle()
    val includeScreenshots by viewModel.includeScreenshotsInSearch.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val syncCounts by viewModel.syncCounts.collectAsStateWithLifecycle()
    val people by viewModel.confirmedPeople.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current

    val speechAvailable = remember(context) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
    }
    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrBlank()) {
                viewModel.submitSearchQuery(spoken)
            }
        }
    }

    val dynamicExamples = remember(people) {
        val firstPerson = people.firstOrNull()?.person?.displayName
        if (!firstPerson.isNullOrBlank()) {
            listOf(
                "$firstPerson ka shaadi wala photo",
                "Wo thand mai chicken",
                "Videos mentioning birthday",
                "$firstPerson in 2024",
                "Screenshots"
            )
        } else {
            EXAMPLE_QUERIES
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Large search field at the top: "Search your memories" + optional microphone
        OutlinedTextField(
            value = query,
            onValueChange = { viewModel.updateSearchQuery(it) },
            placeholder = {
                Text(
                    "Search your memories",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = "Search",
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (query.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                onDismissVoiceAlternates()
                                viewModel.updateSearchQuery("")
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("search_clear_button")
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear search")
                        }
                    }
                    if (onOpenVoiceSearch != null || (query.isEmpty() && speechAvailable)) {
                        IconButton(
                            onClick = {
                                keyboard?.hide()
                                if (onOpenVoiceSearch != null) {
                                    onOpenVoiceSearch()
                                } else {
                                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                        putExtra(
                                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                                        )
                                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Search your memories")
                                    }
                                    voiceLauncher.launch(intent)
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("search_mic_button")
                        ) {
                            Icon(
                                Icons.Filled.Mic,
                                contentDescription = "Voice search",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = {
                    keyboard?.hide()
                    viewModel.submitSearchQuery(query)
                }
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("search_input_field")
        )

        if (voiceAlternates.isNotEmpty() && query.isNotBlank()) {
            VoiceAlternateTranscriptStrip(
                alternates = voiceAlternates,
                onSelectAlternate = { alt ->
                    onDismissVoiceAlternates()
                    viewModel.submitSearchQuery(alt)
                },
                onDismiss = onDismissVoiceAlternates
            )
        }

        if (query.isBlank()) {
            // Zero-state: recent searches + helpful examples + pending PC note
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                val waiting = syncCounts.waitingCount + syncCounts.failedCount
                if (waiting > 0) {
                    item {
                        PendingSearchNoticeCard(
                            pendingCount = waiting,
                            onOpenPcSync = onOpenPcSync
                        )
                    }
                }

                if (prefs.recentSearches.isNotEmpty()) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Recent searches",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            TextButton(
                                onClick = { viewModel.clearRecentSearches() },
                                modifier = Modifier.testTag("search_clear_recents_button")
                            ) {
                                Text("Clear")
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            prefs.recentSearches.forEach { recent ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { viewModel.submitSearchQuery(recent) }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            Icons.Filled.History,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = recent,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = { viewModel.removeRecentSearch(recent) },
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.Close,
                                            contentDescription = "Remove recent search",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    Text(
                        text = "Try searching for",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(Modifier.height(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        dynamicExamples.forEach { example ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { viewModel.submitSearchQuery(example) }
                                    .testTag("search_example_${example.lowercase().replace(" ", "_")}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Icon(
                                        Icons.Outlined.AutoAwesome,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = example,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Active search results
            val resp = response
            if (isSearching && resp == null) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (resp != null) {
                val allFlatItems = remember(resp) { resp.allResults.map { it.timelineItem } }

                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 92.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("search_results_list")
                ) {
                    // Removable parsed filter chips
                    item {
                        ParsedFilterChipsRow(
                            parsed = resp.parsed,
                            includeScreenshots = includeScreenshots,
                            onDropFilter = { key -> viewModel.toggleDropFilter(key) },
                            onToggleScreenshots = { viewModel.setIncludeScreenshotsInSearch(!includeScreenshots) }
                        )
                    }

                    // Typo / alias suggestion chips if any
                    if (resp.parsed.suggestions.isNotEmpty()) {
                        item {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(resp.parsed.suggestions) { s ->
                                    FilterChip(
                                        selected = false,
                                        onClick = {
                                            val tokenRegex = Regex(
                                                "(?<![\\p{L}\\p{N}_])${Regex.escape(s.originalToken)}(?![\\p{L}\\p{N}_])",
                                                RegexOption.IGNORE_CASE
                                            )
                                            val replaced = if (tokenRegex.containsMatchIn(query)) {
                                                query.replace(tokenRegex, Regex.escapeReplacement(s.suggestedText))
                                            } else {
                                                query.replace(s.originalToken, s.suggestedText, ignoreCase = true)
                                            }
                                            viewModel.submitSearchQuery(replaced)
                                        },
                                        label = {
                                            Text(
                                                text = "Did you mean \"${s.suggestedText}\"?",
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        modifier = Modifier.testTag(
                                            "search_suggestion_${s.suggestedText.lowercase(Locale.US).replace(" ", "_")}"
                                        )
                                    )
                                }
                            }
                        }
                    }

                    // Notice if recent items are still waiting for PC analysis
                    if (resp.pendingPcCount > 0) {
                        item {
                            PendingSearchNoticeCard(
                                pendingCount = resp.pendingPcCount,
                                onOpenPcSync = onOpenPcSync
                            )
                        }
                    }

                    // Exact results section
                    if (resp.exactResults.isNotEmpty()) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Exact results (${resp.exactResults.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("search_exact_header")
                                )
                                if (prefs.showTechnicalSearchDetails) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${resp.elapsedMs}ms · pool ${resp.candidatePoolSize}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                        items(
                            items = resp.exactResults,
                            key = { "exact_${it.timelineItem.copy.mobileUri}_${it.matchedTimestampSec ?: -1.0}" }
                        ) { card ->
                            val flatIdx = allFlatItems.indexOf(card.timelineItem).coerceAtLeast(0)
                            SearchResultRowCard(
                                card = card,
                                showTechnicalDetails = prefs.showTechnicalSearchDetails,
                                onClick = { onOpenViewer(allFlatItems, flatIdx, card.matchedTimestampSec) }
                            )
                        }
                    }

                    // Clearly labeled Related results section
                    if (resp.relatedResults.isNotEmpty()) {
                        item {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Related results (${resp.relatedResults.size})",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("search_related_header")
                            )
                        }
                        items(
                            items = resp.relatedResults,
                            key = { "rel_${it.timelineItem.copy.mobileUri}_${it.matchedTimestampSec ?: -1.0}" }
                        ) { card ->
                            val flatIdx = allFlatItems.indexOf(card.timelineItem).coerceAtLeast(0)
                            SearchResultRowCard(
                                card = card,
                                showTechnicalDetails = prefs.showTechnicalSearchDetails,
                                onClick = { onOpenViewer(allFlatItems, flatIdx, card.matchedTimestampSec) }
                            )
                        }
                    }

                    if (resp.exactResults.isEmpty() && resp.relatedResults.isEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 40.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "No matching memories found",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = if (resp.pendingPcCount > 0) {
                                        "Try removing a filter chip, or sync ${resp.pendingPcCount} waiting items with your PC."
                                    } else {
                                        "Try fewer words, another name, or include screenshots."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ParsedFilterChipsRow(
    parsed: ParsedQuery,
    includeScreenshots: Boolean,
    onDropFilter: (String) -> Unit,
    onToggleScreenshots: () -> Unit
) {
    val chips = mutableListOf<Pair<String, String>>()
    parsed.personSlots.forEach { slot ->
        val dropKey = slot.filterKey.ifBlank { "person:${slot.label.lowercase(Locale.US)}" }
        chips.add(dropKey to "Person: ${slot.label}")
    }
    parsed.excludedPersonSlots.forEach { slot ->
        val dropKey = slot.filterKey.ifBlank { "exclude_person:${slot.label.lowercase(Locale.US)}" }
        chips.add(dropKey to "Without: ${slot.label}")
    }
    parsed.placeFilter?.let {
        val dropKey = parsed.placeFilterKey ?: "place:${it.lowercase(Locale.US)}"
        chips.add(dropKey to "Place: $it")
    }
    parsed.yearFilter?.let { chips.add("year" to "Year: $it") }
    parsed.monthFilter?.let { chips.add("month" to "Month: $it") }
    parsed.dayDateLabel?.let { chips.add("day_date" to "Date: $it") }
    parsed.seasonHint?.let { chips.add("season" to "Season: $it") }
    parsed.solarLabel?.let { chips.add("solar" to "Time: $it") }
    parsed.mediaTypeHint?.let {
        chips.add("media_type" to if (it == "video") "Videos" else "Photos")
    }
    if (parsed.explicitlyRequestsScreenshots) {
        chips.add("screenshots" to "Screenshots")
    }
    if (parsed.explicitlyExcludesScreenshots) {
        chips.add("no_screenshots" to "No screenshots")
    }
    val visualSummary = (
        parsed.semanticEmbeddingQuery
            ?: parsed.rewrittenVisualQuery
            ?: parsed.semanticTerms.joinToString(" ")
        ).trim()

    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        items(chips) { (key, label) ->
            InputChip(
                selected = true,
                onClick = { onDropFilter(key) },
                label = {
                    Text(
                        text = label,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Remove $label filter",
                        modifier = Modifier.size(16.dp)
                    )
                },
                modifier = Modifier.testTag("search_filter_chip_$key")
            )
        }
        if (parsed.isStrictExactMode) {
            item {
                FilterChip(
                    selected = true,
                    onClick = {},
                    label = {
                        Text(
                            text = "Exact only",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier.testTag("search_exact_mode_chip")
                )
            }
        }
        items(parsed.extractedIdentifiers) { code ->
            FilterChip(
                selected = true,
                onClick = {},
                label = {
                    Text(
                        text = "ID: $code",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                modifier = Modifier.testTag("search_id_chip_${code.lowercase(Locale.US).replace(" ", "_")}")
            )
        }
        if (visualSummary.isNotEmpty()) {
            item {
                FilterChip(
                    selected = false,
                    onClick = {},
                    label = {
                        Text(
                            text = "Visual: $visualSummary",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier.testTag("search_visual_summary_chip")
                )
            }
        }
        if (!parsed.explicitlyRequestsScreenshots && !parsed.explicitlyExcludesScreenshots) {
            item {
                FilterChip(
                    selected = includeScreenshots,
                    onClick = onToggleScreenshots,
                    label = {
                        Text(
                            text = "Include screenshots",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier.testTag("search_include_screenshots_chip")
                )
            }
        }
    }
}

@Composable
private fun SearchResultRowCard(
    card: SearchMatchCard,
    showTechnicalDetails: Boolean,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val item = card.timelineItem
    val media = item.item
    val isVideo = media?.mediaType == "video"
    var techExpanded by remember { mutableStateOf(false) }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("search_result_card")
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(Uri.parse(item.copy.mobileUri))
                            .crossfade(true)
                            .size(300)
                            .build(),
                        contentDescription = item.copy.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (isVideo) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Icon(
                                    Icons.Filled.PlayArrow,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier.size(11.dp)
                                )
                                Text(
                                    text = card.matchedTimestampSec?.let { formatTimestampSec(it) }
                                        ?: formatDurationMs((media.durationSec * 1000.0).toLong()),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.surface,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = card.whyLine.ifBlank { item.copy.displayName },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle = buildList {
                        media?.captureDateOnly?.takeIf { it.isNotBlank() }?.let { add(it) }
                        media?.placeName?.takeIf { it.isNotBlank() }?.let { add(it) }
                        item.copy.album.takeIf { it.isNotBlank() }?.let { add(it) }
                    }.joinToString(" · ")
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!card.matchedMomentSnippet.isNullOrBlank()) {
                        Text(
                            text = card.matchedMomentSnippet,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (showTechnicalDetails && card.technicalDebugSummary.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { techExpanded = !techExpanded }
                        .padding(vertical = 4.dp)
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (techExpanded) "Hide technical details" else "Technical details",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (techExpanded) {
                    Text(
                        text = card.technicalDebugSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingSearchNoticeCard(
    pendingCount: Int,
    onOpenPcSync: () -> Unit
) {
    val semantic = LocalGallerySemanticColors.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = semantic.warningContainer.copy(alpha = 0.7f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onOpenPcSync)
            .testTag("search_pending_pc_notice")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                Icons.Filled.Computer,
                contentDescription = null,
                tint = semantic.warning,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = "$pendingCount recent items are waiting for PC analysis. Tap to sync.",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
