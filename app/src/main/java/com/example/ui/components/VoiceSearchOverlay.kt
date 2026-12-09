package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.search.VoiceLanguageMode
import com.example.search.VoiceSearchState
import com.example.search.VoiceSessionPhase
import com.example.ui.theme.LocalGallerySemanticColors

private val VOICE_QUICK_HINGLISH_EXAMPLES = listOf(
    "wo thand mai chicken",
    "bharat ka saadi wala photo",
    "मम्मी के साथ गोवा"
)

/**
 * Prominent Material 3 floating voice search action button shown across root gallery tabs.
 * Gives one-tap Hinglish / Hindi / English voice search access with live listening indication.
 */
@Composable
fun FloatingVoiceSearchButton(
    isListening: Boolean,
    expanded: Boolean,
    reducedMotion: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val label = if (isListening) {
        stringResource(R.string.voice_listening_short)
    } else {
        stringResource(R.string.voice_fab_label)
    }
    val cd = if (isListening) {
        stringResource(R.string.cd_voice_listening)
    } else {
        stringResource(R.string.cd_voice_search)
    }

    val pulseScale = if (isListening && !reducedMotion) {
        val infinite = rememberInfiniteTransition(label = "voice_fab_pulse")
        val animated by infinite.animateFloat(
            initialValue = 1f,
            targetValue = 1.06f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 650, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "voice_fab_scale"
        )
        animated
    } else 1f

    val containerColor = if (isListening) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.primary
    }
    val contentColor = if (isListening) {
        MaterialTheme.colorScheme.onSecondary
    } else {
        MaterialTheme.colorScheme.onPrimary
    }

    ExtendedFloatingActionButton(
        onClick = onClick,
        expanded = expanded,
        shape = RoundedCornerShape(20.dp),
        containerColor = containerColor,
        contentColor = contentColor,
        elevation = FloatingActionButtonDefaults.elevation(
            defaultElevation = 6.dp,
            pressedElevation = 8.dp
        ),
        icon = {
            Icon(
                imageVector = if (isListening) Icons.Filled.GraphicEq else Icons.Filled.Mic,
                contentDescription = null,
                modifier = Modifier.size(24.dp)
            )
        },
        text = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        },
        modifier = modifier
            .heightIn(min = 56.dp)
            .scale(pulseScale)
            .testTag("floating_voice_search_button")
            .semantics { contentDescription = cd }
    )
}

/**
 * In-window bottom sheet overlay providing immediate word-by-word speech-to-text feedback,
 * live reactive waveform visualization, Hinglish / Hindi / English switching, and graceful
 * permission/error recovery without external Activity popups.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceSearchLiveSheet(
    state: VoiceSearchState,
    reducedMotion: Boolean = false,
    onSelectLanguage: (VoiceLanguageMode) -> Unit,
    onMicPrimaryAction: () -> Unit,
    onCommitQuery: (String) -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    BackHandler(enabled = state.isOverlayVisible) {
        onDismiss()
    }

    AnimatedVisibility(
        visible = state.isOverlayVisible,
        enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(180)),
        exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(150))
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter
        ) {
            // Backdrop scrim sibling (tapping outside the sheet dismisses without wrapping sheet semantics)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.52f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
                    .testTag("voice_search_overlay_scrim")
            )

            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
                shadowElevation = 12.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 560.dp)
                    .animateEnterExit(
                        enter = if (reducedMotion) EnterTransition.None else slideInVertically(tween(220)) { it / 2 },
                        exit = if (reducedMotion) ExitTransition.None else slideOutVertically(tween(180)) { it / 2 }
                    )
                    .pointerInput(Unit) { detectTapGestures {} }
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("voice_search_live_sheet")
            ) {
                val semantic = LocalGallerySemanticColors.current
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                        // Drag handle pill
                        Box(
                            modifier = Modifier
                                .width(40.dp)
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.outlineVariant)
                        )

                        // Header row: status pill + close button
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val (badgeBg, badgeDot, badgeText) = when (state.phase) {
                                VoiceSessionPhase.LISTENING, VoiceSessionPhase.PREPARING -> Triple(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    MaterialTheme.colorScheme.primary,
                                    state.statusMessage.ifBlank { stringResource(R.string.voice_listening_status) }
                                )
                                VoiceSessionPhase.PROCESSING -> Triple(
                                    MaterialTheme.colorScheme.secondaryContainer,
                                    MaterialTheme.colorScheme.secondary,
                                    state.statusMessage.ifBlank { stringResource(R.string.voice_processing_status) }
                                )
                                VoiceSessionPhase.ERROR, VoiceSessionPhase.UNAVAILABLE -> Triple(
                                    MaterialTheme.colorScheme.errorContainer,
                                    MaterialTheme.colorScheme.error,
                                    state.statusMessage.ifBlank { stringResource(R.string.voice_error_status) }
                                )
                                VoiceSessionPhase.IDLE -> Triple(
                                    semantic.readyContainer,
                                    semantic.ready,
                                    state.statusMessage.ifBlank { stringResource(R.string.voice_ready_status) }
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = badgeBg,
                                modifier = Modifier.testTag("voice_status_badge")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(badgeDot)
                                    )
                                    Text(
                                        text = badgeText,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("voice_overlay_close_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.cd_voice_close),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // Language mode chips (Hinglish / Hindi / English) on a single scrollable row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            VoiceLanguageMode.entries.forEach { mode ->
                                val selected = state.languageMode == mode
                                FilterChip(
                                    selected = selected,
                                    onClick = { onSelectLanguage(mode) },
                                    label = {
                                        Text(
                                            text = mode.chipLabel,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    },
                                    modifier = Modifier.testTag("voice_lang_${mode.name.lowercase()}")
                                )
                            }
                        }

                        // Hero Live Speech-to-Text Transcript Card
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 72.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val transcript = state.liveDisplayText
                                if (transcript.isNotBlank()) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "“$transcript”",
                                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Medium),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.testTag("voice_live_transcript")
                                        )
                                        if (state.isListeningOrPreparing) {
                                            Text(
                                                text = stringResource(R.string.voice_tap_to_search_now),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                } else if (!state.errorMessage.isNullOrBlank()) {
                                    Text(
                                        text = state.errorMessage,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("voice_error_message")
                                    )
                                } else {
                                    Text(
                                        text = state.languageMode.hintExample,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("voice_hint_prompt")
                                    )
                                }
                            }
                        }

                        // Live Reactive Audio Waveform (immediate audio feedback)
                        VoiceWaveformVisualizer(
                            rmsLevel = state.rmsLevel,
                            isActive = state.isListeningOrPreparing,
                            reducedMotion = reducedMotion,
                            modifier = Modifier
                                .fillMaxWidth(0.72f)
                                .height(28.dp)
                                .testTag("voice_waveform")
                        )

                        // Primary Mic / Stop-and-Search circular control + Permission recovery
                        if (state.isPermissionDenied) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = onRequestMicPermission,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("voice_grant_permission_button")
                                ) {
                                    Icon(Icons.Filled.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.voice_allow_mic))
                                }
                                OutlinedButton(
                                    onClick = onOpenAppSettings,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("voice_open_settings_button")
                                ) {
                                    Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.voice_settings))
                                }
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                val isActive = state.isListeningOrPreparing
                                val hasTranscript = state.liveDisplayText.isNotBlank()
                                val actionColor = when {
                                    isActive && hasTranscript -> MaterialTheme.colorScheme.primary
                                    isActive -> MaterialTheme.colorScheme.secondary
                                    state.phase == VoiceSessionPhase.UNAVAILABLE -> MaterialTheme.colorScheme.surfaceContainerHigh
                                    else -> MaterialTheme.colorScheme.primary
                                }
                                val actionContentColor = when {
                                    isActive && hasTranscript -> MaterialTheme.colorScheme.onPrimary
                                    isActive -> MaterialTheme.colorScheme.onSecondary
                                    state.phase == VoiceSessionPhase.UNAVAILABLE -> MaterialTheme.colorScheme.onSurfaceVariant
                                    else -> MaterialTheme.colorScheme.onPrimary
                                }

                                Surface(
                                    shape = CircleShape,
                                    color = actionColor,
                                    tonalElevation = 4.dp,
                                    shadowElevation = 6.dp,
                                    modifier = Modifier
                                        .size(68.dp)
                                        .clip(CircleShape)
                                        .clickable(
                                            enabled = state.phase != VoiceSessionPhase.UNAVAILABLE,
                                            onClick = onMicPrimaryAction
                                        )
                                        .testTag("voice_mic_action_button")
                                        .semantics {
                                            contentDescription = when {
                                                isActive && hasTranscript -> "Search spoken query now"
                                                isActive -> "Stop listening"
                                                else -> "Start listening again"
                                            }
                                        }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = when {
                                                isActive && hasTranscript -> Icons.Filled.Search
                                                isActive -> Icons.Filled.Stop
                                                state.phase == VoiceSessionPhase.ERROR -> Icons.Filled.Refresh
                                                state.phase == VoiceSessionPhase.UNAVAILABLE -> Icons.Filled.MicOff
                                                else -> Icons.Filled.Mic
                                            },
                                            contentDescription = null,
                                            tint = actionContentColor,
                                            modifier = Modifier.size(30.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Quick Hinglish / Hindi voice query chips when error or speech service is unavailable
                        if (state.phase == VoiceSessionPhase.ERROR ||
                            state.phase == VoiceSessionPhase.UNAVAILABLE
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.voice_try_saying_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    VOICE_QUICK_HINGLISH_EXAMPLES.forEachIndexed { idx, sample ->
                                        SuggestionChip(
                                            onClick = { onCommitQuery(sample) },
                                            label = {
                                                Text(
                                                    text = sample,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            modifier = Modifier.testTag("voice_sample_chip_$idx")
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(2.dp))
                    }
                }
        }
    }
}

/**
 * Seven-bar live reactive audio amplitude visualizer driven by [rmsLevel].
 */
@Composable
private fun VoiceWaveformVisualizer(
    rmsLevel: Float,
    isActive: Boolean,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val smoothedRms by animateFloatAsState(
        targetValue = if (isActive) rmsLevel.coerceIn(0.08f, 1f) else 0.08f,
        animationSpec = tween(durationMillis = if (reducedMotion) 1 else 90),
        label = "voice_rms_smooth"
    )
    val idleWave = if (isActive && !reducedMotion) {
        val infinite = rememberInfiniteTransition(label = "voice_idle_wave")
        val phase by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 6.2831855f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "voice_wave_phase"
        )
        phase
    } else 0f

    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.outlineVariant

    Canvas(modifier = modifier) {
        val barCount = 7
        val spacing = size.width / (barCount * 2f)
        val barWidth = (spacing * 0.72f).coerceIn(6f, 16f)
        val totalSpan = (barCount - 1) * spacing * 2f + barWidth
        val startX = (size.width - totalSpan) / 2f
        val centerY = size.height / 2f
        val barWeights = floatArrayOf(0.45f, 0.75f, 0.92f, 1.0f, 0.92f, 0.75f, 0.45f)

        for (i in 0 until barCount) {
            val ripple = if (isActive && !reducedMotion) {
                0.15f * kotlin.math.sin(idleWave + i * 0.85f)
            } else 0f
            val level = if (isActive) {
                ((smoothedRms * barWeights[i]) + ripple).coerceIn(0.18f, 1f)
            } else {
                0.2f * barWeights[i]
            }
            val barHeight = (size.height * level).coerceAtLeast(barWidth)
            val x = startX + i * spacing * 2f
            drawRoundRect(
                color = if (isActive) activeColor else inactiveColor,
                topLeft = Offset(x, centerY - barHeight / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

/**
 * Compact alternate-transcript banner displayed on SearchScreen when the speech engine returns
 * alternative Hinglish/Hindi spellings so users can switch with one tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceAlternateTranscriptStrip(
    alternates: List<String>,
    onSelectAlternate: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (alternates.isEmpty()) return
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("voice_alternates_strip")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.voice_did_you_say),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.cd_voice_dismiss_alternates),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                alternates.forEachIndexed { idx, alt ->
                    SuggestionChip(
                        onClick = { onSelectAlternate(alt) },
                        label = {
                            Text(
                                text = alt,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        modifier = Modifier.testTag("voice_alt_chip_$idx")
                    )
                }
            }
        }
    }
}
