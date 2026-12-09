package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.MergeType
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.GalleryRepository
import com.example.data.db.AlbumSummary
import com.example.data.db.ClusterAlbumCoverageRow
import com.example.data.db.ClusterFaceTileRow
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonAlbumCoverageRow
import com.example.data.db.PersonWithCount
import com.example.domain.QuickFamilyAlias
import com.example.domain.RelationshipRules
import com.example.ui.components.FaceCropImage
import kotlinx.coroutines.flow.Flow

private enum class ClusterManagerTab(val label: String) {
    NEEDS_NAME("Needs Name"),
    NAMED_FAMILY("Named Family"),
    ALL("All")
}

private sealed class ClusterInspectTarget {
    data class UnnamedCluster(val group: PcPersonLinkEntity) : ClusterInspectTarget()
    data class NamedPerson(val person: PersonWithCount) : ClusterInspectTarget()
}

private data class QuickTagRequest(
    val group: PcPersonLinkEntity,
    val presetAlias: QuickFamilyAlias? = null
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FaceClusterManagerScreen(
    unnamedGroups: List<PcPersonLinkEntity>,
    confirmedPeople: List<PersonWithCount>,
    albums: List<AlbumSummary>,
    clusterCoverageMap: Map<String, ClusterAlbumCoverageRow>,
    personCoverageMap: Map<Long, PersonAlbumCoverageRow>,
    observeClusterFaceTiles: (pcId: String, pcPersonId: String) -> Flow<List<ClusterFaceTileRow>>,
    observePersonFaceTiles: (personId: Long) -> Flow<List<ClusterFaceTileRow>>,
    onBack: () -> Unit,
    onOpenPcSync: () -> Unit,
    onQuickTagCluster: (
        pcId: String,
        pcPersonId: String,
        displayName: String,
        relationshipKey: String?,
        extraAliases: List<String>,
        isSelf: Boolean,
        mergeIntoPersonId: Long?
    ) -> Unit,
    onAddFamilyAliasToPerson: (personId: Long, alias: String, relationshipKey: String?, extraAliases: List<String>) -> Unit,
    onMergeUnnamedClusters: (targetPcId: String, targetPcPersonId: String, sourcePcId: String, sourcePcPersonId: String) -> Unit,
    onLinkClusterToPerson: (pcId: String, pcPersonId: String, targetPersonId: Long) -> Unit,
    onSplitFacesFromCluster: (pcId: String, pcPersonId: String, faceIds: List<Long>) -> Unit,
    onSplitFacesFromPerson: (personId: Long, faceIds: List<Long>, newName: String?, newRel: String?, newAliases: List<String>) -> Unit,
    onHideCluster: (pcId: String, pcPersonId: String) -> Unit,
    onOpenPersonDetail: (Long) -> Unit,
    initialInspectPersonId: Long? = null
) {
    BackHandler { onBack() }

    var activeTab by remember {
        mutableStateOf(
            if (unnamedGroups.isNotEmpty() || initialInspectPersonId == null) {
                ClusterManagerTab.NEEDS_NAME
            } else {
                ClusterManagerTab.NAMED_FAMILY
            }
        )
    }
    var selectedAlbumBucket by remember { mutableStateOf<String?>(null) }
    var quickTagRequest by remember { mutableStateOf<QuickTagRequest?>(null) }
    var mergeSourceCluster by remember { mutableStateOf<PcPersonLinkEntity?>(null) }
    var aliasTargetPerson by remember { mutableStateOf<PersonWithCount?>(null) }
    var hasConsumedInitialInspect by remember(initialInspectPersonId) { mutableStateOf(false) }
    var inspectTarget by remember {
        mutableStateOf<ClusterInspectTarget?>(
            initialInspectPersonId?.let { pid ->
                confirmedPeople.firstOrNull { it.person.id == pid }?.let { ClusterInspectTarget.NamedPerson(it) }
            }
        )
    }

    LaunchedEffect(initialInspectPersonId, confirmedPeople) {
        if (initialInspectPersonId != null && !hasConsumedInitialInspect) {
            val match = confirmedPeople.firstOrNull { it.person.id == initialInspectPersonId }
            if (match != null) {
                inspectTarget = ClusterInspectTarget.NamedPerson(match)
                hasConsumedInitialInspect = true
            }
        }
    }

    val activeAlbums = remember(albums) { albums.filter { !it.isExcluded } }

    val filteredUnnamed = remember(unnamedGroups, selectedAlbumBucket, clusterCoverageMap) {
        if (selectedAlbumBucket == null) {
            unnamedGroups
        } else {
            unnamedGroups.filter { g ->
                val cov = clusterCoverageMap[GalleryRepository.clusterKey(g.pcId, g.pcPersonId)]
                val buckets = GalleryRepository.splitAlbumCoverage(cov?.bucketIdsCsv)
                selectedAlbumBucket in buckets
            }
        }
    }

    val filteredPeople = remember(confirmedPeople, selectedAlbumBucket, personCoverageMap) {
        if (selectedAlbumBucket == null) {
            confirmedPeople
        } else {
            confirmedPeople.filter { p ->
                val cov = personCoverageMap[p.person.id]
                val buckets = GalleryRepository.splitAlbumCoverage(cov?.bucketIdsCsv)
                selectedAlbumBucket in buckets
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.face_cluster_manager_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${unnamedGroups.size} unnamed · ${confirmedPeople.size} family tagged",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("cluster_manager_back_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("cluster_manager_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Face Groups & Family Aliases Overview Card
            item(key = "cluster_overview_hero") {
                FaceGroupsHeaderCard(
                    unnamedCount = unnamedGroups.size,
                    namedCount = confirmedPeople.size,
                    selectedAlbumName = activeAlbums.firstOrNull { it.bucketId == selectedAlbumBucket }?.albumName,
                    onOpenPcSync = onOpenPcSync
                )
            }

            // 2. Album Filter Strip (All Albums vs specific photo album)
            if (activeAlbums.isNotEmpty()) {
                item(key = "album_filter_strip") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Default.PhotoAlbum,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Filter by photo album",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.testTag("cluster_album_filter_row")
                        ) {
                            item(key = "album_all") {
                                FilterChip(
                                    selected = selectedAlbumBucket == null,
                                    onClick = { selectedAlbumBucket = null },
                                    label = { Text("All Albums (${activeAlbums.size})") },
                                    modifier = Modifier.testTag("cluster_album_chip_all")
                                )
                            }
                            items(activeAlbums, key = { "${it.volumeName}_${it.bucketId}" }) { album ->
                                FilterChip(
                                    selected = selectedAlbumBucket == album.bucketId,
                                    onClick = {
                                        selectedAlbumBucket = if (selectedAlbumBucket == album.bucketId) null else album.bucketId
                                    },
                                    label = { Text("${album.albumName} (${album.itemCount})") },
                                    modifier = Modifier.testTag("cluster_album_chip_${album.bucketId}")
                                )
                            }
                        }
                    }
                }
            }

            // 3. Filter Tabs: Needs Name / Named Family / All
            item(key = "cluster_tabs") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ClusterManagerTab.entries.forEach { tab ->
                        val count = when (tab) {
                            ClusterManagerTab.NEEDS_NAME -> filteredUnnamed.size
                            ClusterManagerTab.NAMED_FAMILY -> filteredPeople.size
                            ClusterManagerTab.ALL -> filteredUnnamed.size + filteredPeople.size
                        }
                        FilterChip(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            label = { Text("${tab.label} ($count)") },
                            modifier = Modifier.testTag("cluster_tab_${tab.name.lowercase()}")
                        )
                    }
                }
            }

            // 4. Unnamed Clusters List with 1-Tap Family Alias Tagging
            val showUnnamed = activeTab == ClusterManagerTab.NEEDS_NAME || activeTab == ClusterManagerTab.ALL
            if (showUnnamed && filteredUnnamed.isNotEmpty()) {
                item(key = "unnamed_header") {
                    Text(
                        text = "Tap a family alias to tag across all albums",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                items(filteredUnnamed, key = { "u_${it.pcId}_${it.pcPersonId}" }) { group ->
                    val cov = clusterCoverageMap[GalleryRepository.clusterKey(group.pcId, group.pcPersonId)]
                    ClusterManagementCard(
                        group = group,
                        coverage = cov,
                        onQuickAliasTap = { preset ->
                            quickTagRequest = QuickTagRequest(group, preset)
                        },
                        onCustomNameTap = {
                            quickTagRequest = QuickTagRequest(group, null)
                        },
                        onInspectFaces = {
                            inspectTarget = ClusterInspectTarget.UnnamedCluster(group)
                        },
                        onMergeTap = {
                            mergeSourceCluster = group
                        },
                        onHideTap = {
                            onHideCluster(group.pcId, group.pcPersonId)
                        }
                    )
                }
            }

            // 5. Named Family Members Section (Quick Alias Add + Outlier Face Split)
            val showNamed = activeTab == ClusterManagerTab.NAMED_FAMILY || activeTab == ClusterManagerTab.ALL
            if (showNamed && filteredPeople.isNotEmpty()) {
                item(key = "named_header") {
                    Text(
                        text = "Named Family & Aliases",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                items(filteredPeople, key = { "p_${it.person.id}" }) { pwc ->
                    val cov = personCoverageMap[pwc.person.id]
                    NamedFamilyClusterCard(
                        personWithCount = pwc,
                        coverage = cov,
                        onOpenDetail = { onOpenPersonDetail(pwc.person.id) },
                        onAddAliasTap = { aliasTargetPerson = pwc },
                        onInspectAndSplit = {
                            inspectTarget = ClusterInspectTarget.NamedPerson(pwc)
                        }
                    )
                }
            }

            // 6. Empty State
            val isEmptyView = (showUnnamed && filteredUnnamed.isEmpty()) &&
                (!showNamed || filteredPeople.isEmpty()) ||
                (activeTab == ClusterManagerTab.NAMED_FAMILY && filteredPeople.isEmpty())
            if (isEmptyView) {
                item(key = "empty_clusters") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.Groups,
                                contentDescription = null,
                                modifier = Modifier.size(44.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = if (selectedAlbumBucket != null) {
                                    "No face groups in this album yet"
                                } else if (activeTab == ClusterManagerTab.NAMED_FAMILY) {
                                    "No tagged family members yet"
                                } else {
                                    "No face groups from your Home PC yet"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Sync photos with your Home PC to discover face groups across albums, then tag Didi, Bhaiya, Mummy, or Papa in one tap.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onOpenPcSync,
                                modifier = Modifier.testTag("empty_cluster_open_sync_button")
                            ) {
                                Icon(Icons.Default.Computer, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Open PC & Sync")
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    // Quick Family Alias Tagging Bottom Sheet (1-tap Didi / Bhaiya / Custom + Optional Merge into Existing)
    quickTagRequest?.let { req ->
        QuickFamilyAliasTagSheet(
            request = req,
            existingPeople = confirmedPeople,
            onDismiss = { quickTagRequest = null },
            onSave = { displayName, relKey, extraAliases, isSelf, mergeIntoId ->
                onQuickTagCluster(
                    req.group.pcId,
                    req.group.pcPersonId,
                    displayName,
                    relKey,
                    extraAliases,
                    isSelf,
                    mergeIntoId
                )
                quickTagRequest = null
            }
        )
    }

    // Merge Unnamed Cluster Picker Dialog (merge into another unnamed cluster OR an existing named family member)
    mergeSourceCluster?.let { source ->
        MergeClusterTargetDialog(
            source = source,
            otherUnnamed = unnamedGroups.filterNot { it.pcId == source.pcId && it.pcPersonId == source.pcPersonId },
            existingPeople = confirmedPeople,
            onDismiss = { mergeSourceCluster = null },
            onMergeIntoCluster = { target ->
                onMergeUnnamedClusters(target.pcId, target.pcPersonId, source.pcId, source.pcPersonId)
                mergeSourceCluster = null
            },
            onMergeIntoPerson = { targetPersonId ->
                onLinkClusterToPerson(source.pcId, source.pcPersonId, targetPersonId)
                mergeSourceCluster = null
            }
        )
    }

    // Quick Add Family Alias Dialog for Named Person
    aliasTargetPerson?.let { pwc ->
        QuickAddAliasToPersonDialog(
            personWithCount = pwc,
            onDismiss = { aliasTargetPerson = null },
            onAddAlias = { alias, relKey, extraAliases ->
                onAddFamilyAliasToPerson(pwc.person.id, alias, relKey, extraAliases)
                aliasTargetPerson = null
            }
        )
    }

    // Cluster / Person Face Inspector & Outlier Split Sheet
    inspectTarget?.let { target ->
        val tilesFlow = remember(target) {
            when (target) {
                is ClusterInspectTarget.UnnamedCluster ->
                    observeClusterFaceTiles(target.group.pcId, target.group.pcPersonId)
                is ClusterInspectTarget.NamedPerson ->
                    observePersonFaceTiles(target.person.person.id)
            }
        }
        val faceTiles by tilesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        ClusterFacesInspectorSheet(
            target = target,
            faceTiles = faceTiles,
            onDismiss = { inspectTarget = null },
            onSplitSelected = { selectedIds, splitName, splitRel, splitAliases ->
                when (target) {
                    is ClusterInspectTarget.UnnamedCluster ->
                        onSplitFacesFromCluster(target.group.pcId, target.group.pcPersonId, selectedIds)
                    is ClusterInspectTarget.NamedPerson ->
                        onSplitFacesFromPerson(target.person.person.id, selectedIds, splitName, splitRel, splitAliases)
                }
                inspectTarget = null
            },
            onQuickAliasFromInspector = { preset ->
                if (target is ClusterInspectTarget.UnnamedCluster) {
                    inspectTarget = null
                    quickTagRequest = QuickTagRequest(target.group, preset)
                } else if (target is ClusterInspectTarget.NamedPerson) {
                    onAddFamilyAliasToPerson(
                        target.person.person.id,
                        preset.alias,
                        preset.relationshipKey,
                        preset.extraAliases
                    )
                }
            }
        )
    }
}

@Composable
private fun FaceGroupsHeaderCard(
    unnamedCount: Int,
    namedCount: Int,
    selectedAlbumName: String?,
    onOpenPcSync: () -> Unit
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("face_groups_overview_card"),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Groups,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.face_grouping_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = selectedAlbumName?.let { "Filtered to $it · $unnamedCount unnamed, $namedCount tagged" }
                            ?: "Organize Home PC face groups across all photo albums and tag Didi, Bhaiya, Mummy, or Papa.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            OutlinedButton(
                onClick = onOpenPcSync,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("cluster_overview_pc_sync_button")
            ) {
                Icon(Icons.Default.Computer, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Sync Latest Face Groups from PC")
            }
        }
    }
}

@Composable
private fun ClusterManagementCard(
    group: PcPersonLinkEntity,
    coverage: ClusterAlbumCoverageRow?,
    onQuickAliasTap: (QuickFamilyAlias) -> Unit,
    onCustomNameTap: () -> Unit,
    onInspectFaces: () -> Unit,
    onMergeTap: () -> Unit,
    onHideTap: () -> Unit
) {
    val samples = remember(group.sampleObservationsJson) {
        GalleryRepository.parseSampleObservations(group.sampleObservationsJson)
    }
    val photoCount = coverage?.photoCount ?: group.observationCount
    val albumNames = remember(coverage?.albumNamesCsv) {
        GalleryRepository.splitAlbumCoverage(coverage?.albumNamesCsv)
    }
    val isLocalSplit = group.pcId == GalleryRepository.LOCAL_CLUSTER_SOURCE_ID

    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cluster_card_${group.pcPersonId}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "$photoCount ${if (photoCount == 1) "photo" else "photos"}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isLocalSplit) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.tertiaryContainer
                            }
                        ) {
                            Text(
                                text = if (isLocalSplit) "Split group" else "Home PC",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (albumNames.isNotEmpty()) {
                        val preview = albumNames.take(3).joinToString(", ") +
                            if (albumNames.size > 3) " +${albumNames.size - 3} more" else ""
                        Text(
                            text = "Across ${albumNames.size} ${if (albumNames.size == 1) "album" else "albums"}: $preview",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(
                    onClick = onHideTap,
                    modifier = Modifier.testTag("cluster_hide_${group.pcPersonId}")
                ) {
                    Icon(
                        Icons.Default.VisibilityOff,
                        contentDescription = "Hide group",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Sample Face Crops Row (clickable to open full inspector & split)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onInspectFaces),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val displaySamples = samples.take(4)
                if (displaySamples.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Face, contentDescription = null)
                    }
                } else {
                    displaySamples.forEach { sample ->
                        FaceCropImage(
                            mobileUri = sample.mobileUri,
                            bboxNorm = sample.bboxNorm,
                            contentDescription = "Face crop in group",
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                    }
                }
            }

            // 1-Tap Quick Family Alias Bar (Didi, Bhaiya, Mummy, Papa, Dadi, Nani, ...)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Quick tag family alias:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(RelationshipRules.QUICK_FAMILY_ALIASES.take(8), key = { it.alias }) { quick ->
                        AssistChip(
                            onClick = { onQuickAliasTap(quick) },
                            label = { Text(quick.label) },
                            leadingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Filled.Label,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.testTag("quick_alias_${group.pcPersonId}_${quick.alias.lowercase()}")
                        )
                    }
                    item(key = "custom_tag") {
                        AssistChip(
                            onClick = onCustomNameTap,
                            label = { Text("Custom…") },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.PersonAdd,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.testTag("quick_alias_custom_${group.pcPersonId}")
                        )
                    }
                }
            }

            // Cluster Management Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onInspectFaces,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("cluster_inspect_${group.pcPersonId}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Inspect & Split", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onMergeTap,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("cluster_merge_${group.pcPersonId}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.MergeType, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Merge", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun NamedFamilyClusterCard(
    personWithCount: PersonWithCount,
    coverage: PersonAlbumCoverageRow?,
    onOpenDetail: () -> Unit,
    onAddAliasTap: () -> Unit,
    onInspectAndSplit: () -> Unit
) {
    val person = personWithCount.person
    val bbox = remember(personWithCount.coverBboxJson) {
        GalleryRepository.parseBbox(personWithCount.coverBboxJson)
    }
    val aliases = remember(person.aliasesJson, person.displayName) {
        GalleryRepository.parseAliases(person.aliasesJson)
            .filterNot { it.equals(person.displayName, ignoreCase = true) }
            .take(5)
    }
    val albumNames = remember(coverage?.albumNamesCsv) {
        GalleryRepository.splitAlbumCoverage(coverage?.albumNamesCsv)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenDetail)
            .testTag("named_family_card_${person.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FaceCropImage(
                    mobileUri = personWithCount.coverUri,
                    bboxNorm = bbox,
                    contentDescription = person.displayName ?: "Family member",
                    modifier = Modifier
                        .size(60.dp)
                        .clip(CircleShape)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = person.displayName ?: "Unnamed",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            append("${personWithCount.mediaCount} ${if (personWithCount.mediaCount == 1) "photo" else "photos"}")
                            if (albumNames.isNotEmpty()) {
                                append(" · ${albumNames.size} ${if (albumNames.size == 1) "album" else "albums"}")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (aliases.isNotEmpty()) {
                        Text(
                            text = "Searchable as: ${aliases.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onAddAliasTap,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("named_add_alias_${person.id}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Label, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("+ Family Alias")
                }
                OutlinedButton(
                    onClick = onInspectAndSplit,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("named_inspect_split_${person.id}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Split Faces")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickFamilyAliasTagSheet(
    request: QuickTagRequest,
    existingPeople: List<PersonWithCount>,
    onDismiss: () -> Unit,
    onSave: (
        displayName: String,
        relationshipKey: String?,
        extraAliases: List<String>,
        isSelf: Boolean,
        mergeIntoPersonId: Long?
    ) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val initialPreset = request.presetAlias
    var selectedQuick by remember(request) { mutableStateOf(initialPreset) }
    var displayName by remember(request) { mutableStateOf(initialPreset?.alias ?: "") }
    var aliasInput by remember(request) {
        mutableStateOf(
            initialPreset?.extraAliases?.take(3)?.joinToString(", ") ?: ""
        )
    }
    var mergeTargetId by remember(request) { mutableStateOf<Long?>(null) }

    // Check if someone already has this alias/relationship so user can optionally merge into them
    val matchingExisting = remember(existingPeople, selectedQuick, displayName) {
        val needle = (selectedQuick?.alias ?: displayName).trim().lowercase()
        val rel = selectedQuick?.relationshipKey
        if (needle.isBlank() && rel == null) emptyList()
        else existingPeople.filter { pwc ->
            val p = pwc.person
            val aliases = GalleryRepository.parseAliases(p.aliasesJson)
            (rel != null && p.relationship.equals(rel, ignoreCase = true)) ||
                (needle.isNotBlank() && (
                    p.displayName.orEmpty().contains(needle, ignoreCase = true) ||
                        aliases.any { it.equals(needle, ignoreCase = true) }
                    ))
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Tag Face Group",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Tap a family alias like Didi or Bhaiya — or type their real name too so searching either name finds all their photos across every album.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(RelationshipRules.QUICK_FAMILY_ALIASES, key = { it.alias }) { quick ->
                    val isSelected = selectedQuick?.alias == quick.alias
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            selectedQuick = if (isSelected) null else quick
                            if (!isSelected) {
                                if (displayName.isBlank() || RelationshipRules.QUICK_FAMILY_ALIASES.any { it.alias.equals(displayName, ignoreCase = true) }) {
                                    displayName = quick.alias
                                }
                                val currentAliases = aliasInput.split(",").map { it.trim() }.filter { it.isNotBlank() }
                                val combined = (listOf(quick.alias) + quick.extraAliases.take(3) + currentAliases)
                                    .distinctBy { it.lowercase() }
                                aliasInput = combined.joinToString(", ")
                            }
                        },
                        label = { Text(quick.label) },
                        modifier = Modifier.testTag("sheet_alias_chip_${quick.alias.lowercase()}")
                    )
                }
            }

            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("Display Name (e.g. Ananya or Didi)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_tag_name_input")
            )

            OutlinedTextField(
                value = aliasInput,
                onValueChange = { aliasInput = it },
                label = { Text("Family aliases & nicknames (comma separated)") },
                placeholder = { Text("didi, sister, behen, दीदी") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_tag_aliases_input")
            )

            if (matchingExisting.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Or merge directly into existing person:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(matchingExisting, key = { it.person.id }) { pwc ->
                            FilterChip(
                                selected = mergeTargetId == pwc.person.id,
                                onClick = {
                                    mergeTargetId = if (mergeTargetId == pwc.person.id) null else pwc.person.id
                                },
                                label = { Text("${pwc.person.displayName ?: "Person"} (${pwc.mediaCount})") }
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                ) {
                    Text("Cancel")
                }
                Button(
                    onClick = {
                        val extra = aliasInput.split(",").map { it.trim() }.filter { it.isNotBlank() } +
                            (selectedQuick?.extraAliases ?: emptyList())
                        onSave(
                            displayName.ifBlank { selectedQuick?.alias ?: "" },
                            selectedQuick?.relationshipKey,
                            extra.distinctBy { it.lowercase() },
                            selectedQuick?.isSelf == true,
                            mergeTargetId
                        )
                    },
                    enabled = displayName.isNotBlank() || selectedQuick != null || mergeTargetId != null,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("quick_tag_save_button")
                ) {
                    Text(if (mergeTargetId != null) "Merge & Tag" else "Save Tag")
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun MergeClusterTargetDialog(
    source: PcPersonLinkEntity,
    otherUnnamed: List<PcPersonLinkEntity>,
    existingPeople: List<PersonWithCount>,
    onDismiss: () -> Unit,
    onMergeIntoCluster: (PcPersonLinkEntity) -> Unit,
    onMergeIntoPerson: (Long) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Merge face group with…") },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (existingPeople.isNotEmpty()) {
                    item {
                        Text(
                            "Named Family Members",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    items(existingPeople, key = { "mp_${it.person.id}" }) { pwc ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onMergeIntoPerson(pwc.person.id) }
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FaceCropImage(
                                mobileUri = pwc.coverUri,
                                bboxNorm = GalleryRepository.parseBbox(pwc.coverBboxJson),
                                contentDescription = pwc.person.displayName,
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    pwc.person.displayName ?: "Unnamed",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    "${pwc.mediaCount} photos",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                if (otherUnnamed.isNotEmpty()) {
                    item {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            "Other Unnamed Groups",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    items(otherUnnamed, key = { "mu_${it.pcId}_${it.pcPersonId}" }) { other ->
                        val sample = remember(other.sampleObservationsJson) {
                            GalleryRepository.parseSampleObservations(other.sampleObservationsJson).firstOrNull()
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onMergeIntoCluster(other) }
                                .padding(8.dp)
                                .testTag("merge_target_cluster_${other.pcPersonId}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FaceCropImage(
                                mobileUri = sample?.mobileUri,
                                bboxNorm = sample?.bboxNorm,
                                contentDescription = "Target group",
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Unnamed group (${other.observationCount} faces)",
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    if (other.pcId == GalleryRepository.LOCAL_CLUSTER_SOURCE_ID) "Split group" else "Home PC",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                if (existingPeople.isEmpty() && otherUnnamed.isEmpty()) {
                    item {
                        Text(
                            "No other groups or people to merge with yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun QuickAddAliasToPersonDialog(
    personWithCount: PersonWithCount,
    onDismiss: () -> Unit,
    onAddAlias: (alias: String, relKey: String?, extraAliases: List<String>) -> Unit
) {
    var selectedQuick by remember { mutableStateOf<QuickFamilyAlias?>(null) }
    var customAlias by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add family alias for ${personWithCount.person.displayName ?: "Person"}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Tap a quick alias or type any nickname (like Didi, Bhaiya, Chotu). Searching that alias will immediately find all their photos across every album.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(RelationshipRules.QUICK_FAMILY_ALIASES, key = { it.alias }) { quick ->
                        FilterChip(
                            selected = selectedQuick?.alias == quick.alias,
                            onClick = {
                                selectedQuick = if (selectedQuick?.alias == quick.alias) null else quick
                                if (selectedQuick != null) customAlias = quick.alias
                            },
                            label = { Text(quick.label) },
                            modifier = Modifier.testTag("add_alias_chip_${quick.alias.lowercase()}")
                        )
                    }
                }
                OutlinedTextField(
                    value = customAlias,
                    onValueChange = { customAlias = it },
                    label = { Text("Alias / Nickname") },
                    placeholder = { Text("e.g. Didi, Bhaiya, Chotu") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("add_alias_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val value = customAlias.trim().ifBlank { selectedQuick?.alias.orEmpty() }
                    if (value.isNotBlank()) {
                        onAddAlias(value, selectedQuick?.relationshipKey, selectedQuick?.extraAliases.orEmpty())
                    }
                },
                enabled = customAlias.isNotBlank() || selectedQuick != null,
                modifier = Modifier.testTag("add_alias_confirm_button")
            ) {
                Text("Add Alias")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClusterFacesInspectorSheet(
    target: ClusterInspectTarget,
    faceTiles: List<ClusterFaceTileRow>,
    onDismiss: () -> Unit,
    onSplitSelected: (faceIds: List<Long>, newName: String?, newRel: String?, newAliases: List<String>) -> Unit,
    onQuickAliasFromInspector: (QuickFamilyAlias) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedFaceIds by remember(target) { mutableStateOf<Set<Long>>(emptySet()) }
    var showSplitNamePrompt by remember { mutableStateOf(false) }
    var splitNewName by remember { mutableStateOf("") }

    val title = when (target) {
        is ClusterInspectTarget.UnnamedCluster -> "Inspect Face Group (${faceTiles.size})"
        is ClusterInspectTarget.NamedPerson -> "${target.person.person.displayName ?: "Person"} · ${faceTiles.size} faces"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        text = if (selectedFaceIds.isEmpty()) {
                            "Tap any face that belongs to a different person to split it out."
                        } else {
                            "${selectedFaceIds.size} ${if (selectedFaceIds.size == 1) "face" else "faces"} selected to split"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selectedFaceIds.isNotEmpty()) {
                    TextButton(onClick = { selectedFaceIds = emptySet() }) {
                        Text("Clear")
                    }
                }
            }

            // Quick family alias bar right inside the inspector
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(RelationshipRules.QUICK_FAMILY_ALIASES.take(6), key = { it.alias }) { quick ->
                    AssistChip(
                        onClick = { onQuickAliasFromInspector(quick) },
                        label = { Text("Tag as ${quick.label}") },
                        leadingIcon = {
                            Icon(Icons.AutoMirrored.Filled.Label, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    )
                }
            }

            if (faceTiles.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 120.dp, max = 320.dp)
                ) {
                    val cols = when {
                        maxWidth >= 520.dp -> 5
                        maxWidth >= 360.dp -> 3
                        else -> 2
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(cols),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("inspector_faces_grid")
                    ) {
                        items(faceTiles, key = { it.face.id }) { tile ->
                            val isSelected = tile.face.id in selectedFaceIds
                            val bbox = remember(tile.face.bboxNormJson) {
                                GalleryRepository.parseBbox(tile.face.bboxNormJson)
                            }
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .border(
                                        border = BorderStroke(
                                            width = if (isSelected) 3.dp else 1.dp,
                                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        selectedFaceIds = if (isSelected) {
                                            selectedFaceIds - tile.face.id
                                        } else {
                                            selectedFaceIds + tile.face.id
                                        }
                                    }
                                    .testTag("inspector_face_tile_${tile.face.id}")
                            ) {
                                FaceCropImage(
                                    mobileUri = tile.mobileUri,
                                    bboxNorm = bbox,
                                    contentDescription = "Face in ${tile.album}",
                                    modifier = Modifier.fillMaxSize()
                                )
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(4.dp)
                                ) {
                                    Text(
                                        text = tile.album,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = "Selected to split",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(4.dp)
                                            .size(22.dp)
                                            .background(MaterialTheme.colorScheme.surface, CircleShape)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showSplitNamePrompt && target is ClusterInspectTarget.NamedPerson) {
                OutlinedTextField(
                    value = splitNewName,
                    onValueChange = { splitNewName = it },
                    label = { Text("Optional: Name for split faces (or leave blank for new group)") },
                    placeholder = { Text("e.g. Bhaiya, Rohan") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("split_new_person_name_input")
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                ) {
                    Text("Done")
                }
                    val canSplit = when (target) {
                        is ClusterInspectTarget.UnnamedCluster ->
                            faceTiles.size >= 2 && selectedFaceIds.isNotEmpty() && selectedFaceIds.size < faceTiles.size
                        is ClusterInspectTarget.NamedPerson ->
                            selectedFaceIds.isNotEmpty()
                    }
                    Button(
                        onClick = {
                            if (target is ClusterInspectTarget.NamedPerson && !showSplitNamePrompt) {
                                showSplitNamePrompt = true
                            } else {
                                val clean = splitNewName.trim().takeIf { it.isNotBlank() }
                                val inferred = RelationshipRules.inferPresetForAlias(clean)
                                onSplitSelected(
                                    selectedFaceIds.toList(),
                                    clean,
                                    inferred?.key,
                                    inferred?.defaultAliases.orEmpty()
                                )
                            }
                        },
                        enabled = canSplit,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("inspector_split_button")
                    ) {
                    Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (showSplitNamePrompt) "Confirm Split"
                        else "Split (${selectedFaceIds.size})"
                    )
                }
            }
        }
    }
}
