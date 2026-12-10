package com.example.ui.screens

import android.net.Uri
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.MergeType
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FaceRetouchingNatural
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonOff
import androidx.compose.material.icons.filled.QuestionMark
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.People
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.data.GalleryRepository
import com.example.data.db.ClusterAlbumCoverageRow
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.TimelineMediaItem
import com.example.data.db.UncertainFaceReviewItem
import com.example.domain.QuickFamilyAlias
import com.example.domain.RelationshipRules
import com.example.ui.GalleryViewModel
import com.example.ui.components.FaceCropImage
import com.example.ui.theme.LocalGallerySemanticColors

@Composable
fun PeopleScreen(
    viewModel: GalleryViewModel,
    onOpenPerson: (Long) -> Unit,
    onOpenPcSync: () -> Unit,
    onOpenFaceReview: () -> Unit = {},
    onOpenClusterManager: () -> Unit = {}
) {
    val confirmedPeople by viewModel.confirmedPeople.collectAsStateWithLifecycle()
    val hiddenPeople by viewModel.hiddenPeople.collectAsStateWithLifecycle()
    val unnamedGroups by viewModel.unnamedPcGroups.collectAsStateWithLifecycle()
    val uncertainFaces by viewModel.uncertainFaces.collectAsStateWithLifecycle()
    val peoplePendingSync by viewModel.peoplePendingSync.collectAsStateWithLifecycle()
    val pairedPcs by viewModel.pairedPcs.collectAsStateWithLifecycle()
    val clusterCoverageMap by viewModel.clusterAlbumCoverageMap.collectAsStateWithLifecycle()

    var namingGroup by remember { mutableStateOf<PcPersonLinkEntity?>(null) }
    var namingPresetAlias by remember { mutableStateOf<QuickFamilyAlias?>(null) }
    var linkingGroup by remember { mutableStateOf<PcPersonLinkEntity?>(null) }
    var showHiddenSection by remember { mutableStateOf(false) }

    if (confirmedPeople.isEmpty() && unnamedGroups.isEmpty() && uncertainFaces.isEmpty() && hiddenPeople.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(80.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer)
            ) {
                Icon(
                    Icons.Filled.Groups,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(38.dp)
                )
            }
            Spacer(Modifier.height(20.dp))
            Text(
                text = "Discover family faces via Home PC",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Pair your Home PC over local Wi-Fi to detect and group faces across all photo albums, then tag Didi, Bhaiya, Mummy, or Papa in one tap.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onOpenPcSync,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .testTag("people_empty_open_sync_button")
            ) {
                Icon(Icons.Filled.Computer, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Open PC & Sync", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier
            .fillMaxSize()
            .testTag("people_list")
    ) {
        // Face Groups & Family Aliases Manager entry banner
        item(key = "face_groups_manager_banner") {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.52f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("people_cluster_manager_card")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            Icons.Filled.Groups,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.face_grouping_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(R.string.face_grouping_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Button(
                        onClick = onOpenClusterManager,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("people_open_cluster_manager_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Filled.Groups, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(R.string.face_grouping_manage_clusters),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Face Review Queue & PC-phone name sync entry banner
        if (uncertainFaces.isNotEmpty() || peoplePendingSync.isNotEmpty() || pairedPcs.isNotEmpty()) {
            item {
                val semantic = LocalGallerySemanticColors.current
                val hasAttention = uncertainFaces.isNotEmpty() || peoplePendingSync.isNotEmpty()
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (hasAttention) semantic.warningContainer else MaterialTheme.colorScheme.surfaceContainerLow
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenFaceReview() }
                        .testTag("people_review_uncertain_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (uncertainFaces.isNotEmpty()) Icons.Filled.QuestionMark else Icons.Filled.Check,
                                contentDescription = null,
                                tint = if (hasAttention) semantic.warning else semantic.ready
                            )
                            Column {
                                Text(
                                    text = when {
                                        uncertainFaces.isNotEmpty() ->
                                            "Review ${uncertainFaces.size} uncertain ${if (uncertainFaces.size == 1) "match" else "matches"}"
                                        peoplePendingSync.isNotEmpty() ->
                                            "${peoplePendingSync.size} name ${if (peoplePendingSync.size == 1) "change" else "changes"} waiting to sync"
                                        else -> "Face Review & PC name sync"
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = when {
                                        uncertainFaces.isNotEmpty() && peoplePendingSync.isNotEmpty() ->
                                            "${peoplePendingSync.size} pending PC name sync · Confirm, reassign, or reject"
                                        uncertainFaces.isNotEmpty() ->
                                            "Open Review Queue to confirm, reassign, or reject matches"
                                        peoplePendingSync.isNotEmpty() ->
                                            "Open Face Review to push updated names to your PC"
                                        else -> "All uncertain faces reviewed & synced with your PC"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        TextButton(
                            onClick = onOpenFaceReview,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(if (uncertainFaces.isNotEmpty()) "Review" else "Open")
                        }
                    }
                }
            }
        }

        // Needs a name (PC-discovered unnamed groups)
        if (unnamedGroups.isNotEmpty()) {
            item {
                Text(
                    text = "Needs a name (${unnamedGroups.size})",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.testTag("people_needs_name_header")
                )
            }
            items(unnamedGroups, key = { "${it.pcId}::${it.pcPersonId}" }) { group ->
                val cov = clusterCoverageMap[GalleryRepository.clusterKey(group.pcId, group.pcPersonId)]
                UnnamedPcGroupCard(
                    group = group,
                    coverage = cov,
                    hasExistingPeople = confirmedPeople.isNotEmpty(),
                    onQuickAliasTap = { preset ->
                        namingPresetAlias = preset
                        namingGroup = group
                    },
                    onName = {
                        namingPresetAlias = null
                        namingGroup = group
                    },
                    onLinkExisting = { linkingGroup = group },
                    onDifferentPeople = { viewModel.splitPcPersonGroup(group.pcId, group.pcPersonId) },
                    onHide = { viewModel.hidePcPersonGroup(group.pcId, group.pcPersonId) }
                )
            }
        }

        // Your people (named / confirmed)
        if (confirmedPeople.isNotEmpty()) {
            item {
                Text(
                    text = "Your people (${confirmedPeople.size})",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.testTag("people_confirmed_header")
                )
            }
            items(confirmedPeople.chunked(2)) { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    pair.forEach { pwc ->
                        PersonGridCard(
                            personWithCount = pwc,
                            onClick = { onOpenPerson(pwc.person.id) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }

        // Hidden people toggle
        if (hiddenPeople.isNotEmpty()) {
            item {
                OutlinedButton(
                    onClick = { showHiddenSection = !showHiddenSection },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("people_toggle_hidden_button")
                ) {
                    Icon(Icons.Filled.VisibilityOff, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (showHiddenSection) "Hide hidden people (${hiddenPeople.size})"
                        else "Show hidden people (${hiddenPeople.size})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (showHiddenSection) {
                items(hiddenPeople, key = { "hidden_${it.id}" }) { hidden ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = hidden.displayName ?: "Hidden person",
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { viewModel.hidePerson(hidden.id, hide = false) }) {
                                Text("Unhide")
                            }
                        }
                    }
                }
            }
        }
    }

    namingGroup?.let { group ->
        val preset = namingPresetAlias
        NameOrEditPersonDialog(
            title = if (preset != null) "Tag as ${preset.label}" else "Name this person",
            initialName = preset?.alias ?: "",
            initialRelationship = preset?.relationshipKey,
            initialIsSelf = preset?.isSelf ?: false,
            initialAliases = preset?.extraAliases?.take(3) ?: emptyList(),
            onDismiss = {
                namingGroup = null
                namingPresetAlias = null
            },
            onConfirm = { name, rel, isSelf, aliases ->
                viewModel.quickTagClusterWithFamilyAlias(
                    pcId = group.pcId,
                    pcPersonId = group.pcPersonId,
                    displayName = name,
                    relationshipKey = rel,
                    extraAliases = aliases,
                    isSelf = isSelf
                )
                namingGroup = null
                namingPresetAlias = null
            }
        )
    }

    linkingGroup?.let { group ->
        LinkToExistingPersonDialog(
            people = confirmedPeople,
            onDismiss = { linkingGroup = null },
            onSelect = { targetId ->
                viewModel.linkPcGroupToExistingPerson(group.pcId, group.pcPersonId, targetId)
                linkingGroup = null
            }
        )
    }
}

@Composable
private fun UnnamedPcGroupCard(
    group: PcPersonLinkEntity,
    coverage: ClusterAlbumCoverageRow? = null,
    hasExistingPeople: Boolean,
    onQuickAliasTap: (QuickFamilyAlias) -> Unit = {},
    onName: () -> Unit,
    onLinkExisting: () -> Unit,
    onDifferentPeople: () -> Unit,
    onHide: () -> Unit
) {
    val samples = remember(group.sampleObservationsJson) {
        GalleryRepository.parseSampleObservations(group.sampleObservationsJson)
    }
    val isLocalSplit = group.pcId == GalleryRepository.LOCAL_CLUSTER_SOURCE_ID
    val albumNames = remember(coverage?.albumNamesCsv) {
        GalleryRepository.splitAlbumCoverage(coverage?.albumNamesCsv)
    }
    val itemCount = coverage?.photoCount ?: group.observationCount
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("unnamed_group_card_${group.pcPersonId}")
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Found in $itemCount ${if (itemCount == 1) "item" else "items"}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            append(if (isLocalSplit) "Split face group" else "Discovered by your Home PC")
                            if (albumNames.isNotEmpty()) {
                                append(" · ")
                                append("${albumNames.size} ${if (albumNames.size == 1) "album" else "albums"}")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onHide,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Filled.VisibilityOff,
                        contentDescription = "Hide this group",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (samples.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(samples.take(5)) { sample ->
                        FaceCropImage(
                            mobileUri = sample.mobileUri,
                            bboxNorm = sample.bboxNorm,
                            contentDescription = "Person sample photo",
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                    }
                }
            }

            // 1-tap quick family aliases (Didi, Bhaiya, Mummy, Papa, Dadi, Nani)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(RelationshipRules.QUICK_FAMILY_ALIASES.take(6), key = { it.alias }) { quick ->
                    AssistChip(
                        onClick = { onQuickAliasTap(quick) },
                        label = { Text(quick.label) },
                        leadingIcon = {
                            Icon(Icons.AutoMirrored.Filled.Label, contentDescription = null, modifier = Modifier.size(14.dp))
                        },
                        modifier = Modifier.testTag("people_quick_alias_${group.pcPersonId}_${quick.alias.lowercase()}")
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = onName,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("name_group_button_${group.pcPersonId}")
                ) {
                    Text("Name", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                if (hasExistingPeople) {
                    OutlinedButton(
                        onClick = onLinkExisting,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("link_group_button_${group.pcPersonId}")
                    ) {
                        Text("Same person", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            TextButton(
                onClick = onDifferentPeople,
                modifier = Modifier.testTag("split_group_button_${group.pcPersonId}")
            ) {
                Icon(Icons.Filled.PersonOff, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Different people", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PersonGridCard(
    personWithCount: PersonWithCount,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semantic = LocalGallerySemanticColors.current
    val person = personWithCount.person
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = modifier
            .clickable(onClick = onClick)
            .testTag("person_card_${person.id}")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                if (personWithCount.coverUri != null) {
                    val coverBbox = remember(personWithCount.coverBboxJson) {
                        GalleryRepository.parseBbox(personWithCount.coverBboxJson)
                    }
                    FaceCropImage(
                        mobileUri = personWithCount.coverUri,
                        bboxNorm = coverBbox,
                        contentDescription = person.displayName ?: "Person",
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        Icons.Filled.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(38.dp)
                    )
                }
            }
            Text(
                text = person.displayName ?: "Unnamed",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = buildString {
                    append("${personWithCount.mediaCount} items")
                    person.relationship?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val displayAliases = remember(person.aliasesJson, person.displayName) {
                GalleryRepository.parseAliases(person.aliasesJson)
                    .filterNot { it.equals(person.displayName, ignoreCase = true) }
                    .take(2)
            }
            if (displayAliases.isNotEmpty()) {
                Text(
                    text = displayAliases.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (person.syncPending) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = semantic.warningContainer
                ) {
                    Text(
                        text = "Waiting to sync",
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.warning,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun PersonDetailScreen(
    personId: Long,
    viewModel: GalleryViewModel,
    onBack: () -> Unit,
    onOpenViewer: (List<TimelineMediaItem>, Int, Double?) -> Unit,
    onOpenFaceReview: (Long) -> Unit = {},
    onOpenClusterManager: (Long) -> Unit = {}
) {
    val allPeople by viewModel.confirmedPeople.collectAsStateWithLifecycle()
    val personWithCount = allPeople.firstOrNull { it.person.id == personId }
    val person = personWithCount?.person
    val mediaItems by remember(personId) { viewModel.observePersonItems(personId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())

    var showEditDialog by remember { mutableStateOf(false) }
    var showMergeDialog by remember { mutableStateOf(false) }
    var showDifferentDialog by remember { mutableStateOf(false) }

    val otherPeople = remember(allPeople, personId) {
        allPeople.filter { it.person.id != personId }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("person_detail_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = person?.displayName ?: "Person",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${mediaItems.size} photos & videos",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(
                    onClick = { showEditDialog = true },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("person_detail_edit_button")
                ) {
                    Icon(Icons.Filled.Edit, contentDescription = "Edit person name and relationship")
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (person != null) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (personWithCount.uncertainCount > 0) {
                        item {
                            Button(
                                onClick = { onOpenFaceReview(person.id) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("person_action_review_uncertain")
                            ) {
                                Icon(Icons.Filled.QuestionMark, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Review ${personWithCount.uncertainCount}", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = { showEditDialog = true },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("person_action_rename")
                        ) {
                            Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Edit name & aliases", maxLines = 1, softWrap = false)
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = { onOpenClusterManager(person.id) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("person_action_manage_faces")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Split faces", maxLines = 1, softWrap = false)
                        }
                    }
                    if (otherPeople.isNotEmpty()) {
                        item {
                            OutlinedButton(
                                onClick = { showMergeDialog = true },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("person_action_merge")
                            ) {
                                Icon(Icons.AutoMirrored.Filled.MergeType, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Merge", maxLines = 1, softWrap = false)
                            }
                        }
                        item {
                            OutlinedButton(
                                onClick = { showDifferentDialog = true },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("person_action_different")
                            ) {
                                Icon(Icons.Filled.PersonOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Not same person", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = {
                                viewModel.hidePerson(person.id, hide = true)
                                onBack()
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("person_action_hide")
                        ) {
                            Icon(Icons.Filled.VisibilityOff, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Hide", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            if (mediaItems.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "No visible photos or videos for this person yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(mediaItems, key = { _, it -> it.copy.mobileUri }) { idx, item ->
                        PhotoGridTile(
                            item = item,
                            isSelected = false,
                            inSelectionMode = false,
                            onClick = { onOpenViewer(mediaItems, idx, null) },
                            onLongClick = {}
                        )
                    }
                }
            }
        }
    }

    if (showEditDialog && person != null) {
        NameOrEditPersonDialog(
            title = "Edit person",
            initialName = person.displayName.orEmpty(),
            initialRelationship = person.relationship,
            initialIsSelf = person.isSelf,
            initialAliases = GalleryRepository.parseAliases(person.aliasesJson),
            onDismiss = { showEditDialog = false },
            onConfirm = { name, rel, isSelf, aliases ->
                viewModel.renameOrUpdatePerson(person.id, name, rel, isSelf, aliases)
                showEditDialog = false
            }
        )
    }

    if (showMergeDialog && person != null) {
        LinkToExistingPersonDialog(
            title = "Merge another person into ${person.displayName ?: "this person"}",
            people = otherPeople,
            onDismiss = { showMergeDialog = false },
            onSelect = { sourceId ->
                viewModel.mergePeople(person.id, listOf(sourceId))
                showMergeDialog = false
            }
        )
    }

    if (showDifferentDialog && person != null) {
        LinkToExistingPersonDialog(
            title = "Keep separate from...",
            people = otherPeople,
            onDismiss = { showDifferentDialog = false },
            onSelect = { otherId ->
                viewModel.markDifferentPeople(person.id, otherId)
                showDifferentDialog = false
            }
        )
    }
}

@Composable
private fun NameOrEditPersonDialog(
    title: String,
    initialName: String,
    initialRelationship: String?,
    initialIsSelf: Boolean,
    initialAliases: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (name: String, relationship: String?, isSelf: Boolean, aliases: List<String>) -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    var selectedRel by remember { mutableStateOf(initialRelationship ?: if (initialIsSelf) "me" else null) }
    var aliasInput by remember { mutableStateOf(initialAliases.joinToString(", ")) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("person_name_input")
                )
                Text(
                    text = "Quick family aliases (Didi, Bhaiya, Mummy…)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(RelationshipRules.QUICK_FAMILY_ALIASES, key = { it.alias }) { quick ->
                        val active = aliasInput.split(",").any { it.trim().equals(quick.alias, ignoreCase = true) } ||
                            name.trim().equals(quick.alias, ignoreCase = true)
                        FilterChip(
                            selected = active,
                            onClick = {
                                if (name.isBlank()) name = quick.alias
                                selectedRel = quick.relationshipKey
                                val existing = aliasInput.split(",").map { it.trim() }.filter { it.isNotBlank() }
                                val merged = (existing + quick.alias + quick.extraAliases.take(2))
                                    .distinctBy { it.lowercase() }
                                aliasInput = merged.joinToString(", ")
                            },
                            label = { Text(quick.label) },
                            modifier = Modifier.testTag("dialog_quick_alias_${quick.alias.lowercase()}")
                        )
                    }
                }
                Text(
                    text = "Relationship (optional)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(RelationshipRules.PRESETS) { preset ->
                        FilterChip(
                            selected = selectedRel.equals(preset.key, ignoreCase = true),
                            onClick = {
                                selectedRel = if (selectedRel.equals(preset.key, ignoreCase = true)) null else preset.key
                            },
                            label = { Text(preset.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = aliasInput,
                    onValueChange = { aliasInput = it },
                    label = { Text("Nicknames / family aliases (comma-separated)") },
                    placeholder = { Text("didi, bhaiya, mummy, papa") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("person_aliases_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val aliases = aliasInput.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    val isSelf = selectedRel.equals("me", ignoreCase = true)
                    onConfirm(name.trim(), selectedRel, isSelf, aliases)
                },
                enabled = name.isNotBlank(),
                modifier = Modifier.testTag("person_dialog_save_button")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun LinkToExistingPersonDialog(
    people: List<PersonWithCount>,
    onDismiss: () -> Unit,
    onSelect: (Long) -> Unit,
    title: String = "Choose person"
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.height(260.dp)
            ) {
                items(people, key = { it.person.id }) { pwc ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(pwc.person.id) }
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = pwc.person.displayName ?: "Unnamed",
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "${pwc.mediaCount} items",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
