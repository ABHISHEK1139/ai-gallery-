package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.MergeType
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import com.example.R
import com.example.ai.OnDeviceAnalyzer
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.TimelineMediaItem
import com.example.domain.RelationshipRules
import com.example.search.QueryParser

@Composable
fun PeopleScreen(
    people: List<PersonWithCount>,
    onOpenPerson: (personId: Long) -> Unit,
    onMergePeople: (targetId: Long, sourceIds: List<Long>) -> Unit,
    onHidePerson: (personId: Long, hide: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var mergeMode by remember { mutableStateOf(false) }
    val selectedForMerge = remember { mutableStateListOf<Long>() }
    var showRareDrawer by remember { mutableStateOf(false) }

    val mainPeople = remember(people) {
        people.filter { !it.person.isIgnored && (!it.person.displayName.isNullOrBlank() || it.photoCount >= 2) }
    }
    val rareOrHidden = remember(people) {
        people.filter { it.person.isIgnored || (it.person.displayName.isNullOrBlank() && it.photoCount < 2) }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Action header with Merge toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (mergeMode) "Select 2+ people to merge" else "Family & Friends",
                style = MaterialTheme.typography.titleMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mergeMode) {
                    TextButton(onClick = {
                        mergeMode = false
                        selectedForMerge.clear()
                    }) {
                        Text("Cancel")
                    }
                    Button(
                        enabled = selectedForMerge.size >= 2,
                        onClick = {
                            val target = selectedForMerge.first()
                            val sources = selectedForMerge.drop(1)
                            onMergePeople(target, sources)
                            mergeMode = false
                            selectedForMerge.clear()
                        },
                        modifier = Modifier.testTag("confirm_merge_people_button")
                    ) {
                        Text("Merge (${selectedForMerge.size})")
                    }
                } else if (mainPeople.size >= 2) {
                    OutlinedButton(
                        onClick = { mergeMode = true },
                        modifier = Modifier.testTag("start_merge_people_button")
                    ) {
                        Icon(Icons.Filled.MergeType, contentDescription = stringResource(R.string.cd_merge_people), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Merge")
                    }
                }
            }
        }

        if (people.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Filled.Face,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(56.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "No faces grouped yet",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Add photos with people or tag faces directly inside any photo. Recurring faces group automatically offline.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("people_grid")
            ) {
                items(mainPeople, key = { it.person.id }) { pwc ->
                    val isSelected = pwc.person.id in selectedForMerge
                    PersonAvatarTile(
                        personWithCount = pwc,
                        isSelected = isSelected,
                        onClick = {
                            if (mergeMode) {
                                if (isSelected) selectedForMerge.remove(pwc.person.id)
                                else selectedForMerge.add(pwc.person.id)
                            } else {
                                onOpenPerson(pwc.person.id)
                            }
                        }
                    )
                }

                if (rareOrHidden.isNotEmpty()) {
                    item(span = { GridItemSpan(3) }) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showRareDrawer = !showRareDrawer }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "More / Rare & Hidden Faces (${rareOrHidden.size})",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Icon(
                                    imageVector = if (showRareDrawer) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                    contentDescription = "Toggle rare faces"
                                )
                            }
                        }
                    }

                    if (showRareDrawer) {
                        items(rareOrHidden, key = { it.person.id }) { pwc ->
                            PersonAvatarTile(
                                personWithCount = pwc,
                                isSelected = pwc.person.id in selectedForMerge,
                                onClick = {
                                    if (pwc.person.isIgnored) {
                                        onHidePerson(pwc.person.id, false)
                                    } else {
                                        onOpenPerson(pwc.person.id)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PersonAvatarTile(
    personWithCount: PersonWithCount,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val p = personWithCount.person
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("person_tile_${p.id}")
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer)
                .then(
                    if (isSelected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape)
                    else Modifier
                ),
            contentAlignment = Alignment.Center
        ) {
            val cropFile = remember(personWithCount.coverCropPath) {
                personWithCount.coverCropPath?.let { java.io.File(it) }?.takeIf { it.exists() }
            }
            val avatarModel: Any? = cropFile ?: personWithCount.coverUri?.let { Uri.parse(it) }
            if (avatarModel != null) {
                AsyncImage(
                    model = avatarModel,
                    contentDescription = p.displayName ?: "Unnamed person",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                val initial = p.displayName?.firstOrNull()?.uppercase() ?: "?"
                Text(
                    text = initial,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            if (isSelected) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Selected for merge",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(24.dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                p.isIgnored -> "${p.displayName ?: "Hidden"} (Hidden)"
                !p.displayName.isNullOrBlank() -> p.displayName
                else -> "Who is this?"
            },
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        val sub = buildList {
            p.relationship?.takeIf { it.isNotBlank() }?.let { add(it.replaceFirstChar { c -> c.uppercase() }) }
            add("${personWithCount.photoCount}")
        }.joinToString(" · ")
        Text(
            text = sub,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PersonDetailScreen(
    personWithCount: PersonWithCount?,
    personPhotos: List<TimelineMediaItem>,
    otherPeople: List<PersonWithCount>,
    personRejections: List<PersonRejectionEntity> = emptyList(),
    onBack: () -> Unit,
    onSavePerson: (personId: Long, name: String, relationship: String?, isSelf: Boolean, aliases: List<String>) -> Unit,
    onHidePerson: (personId: Long, hide: Boolean) -> Unit,
    onRejectLookalike: (uuidA: String, uuidB: String) -> Unit,
    onMergeWith: (targetId: Long, sourceId: Long) -> Unit,
    onOpenMedia: (mediaId: Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    if (personWithCount == null) {
        Box(
            modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.Center
        ) {
            Text("Person not found")
        }
        return
    }
    val person = personWithCount.person
    var showEditorSheet by remember { mutableStateOf(person.displayName.isNullOrBlank()) }

    val lookalikeCandidate = remember(otherPeople, person, personRejections) {
        if (person.displayName.isNullOrBlank()) {
            null
        } else {
            val rejectedPairs = personRejections.map { it.personAUuid to it.personBUuid }.toSet()
            val myCentroid = OnDeviceAnalyzer.jsonToFloatArray(person.mobileCentroidJson)
            otherPeople
                .asSequence()
                .filter { cand ->
                    cand.person.id != person.id &&
                        !cand.person.isIgnored &&
                        cand.person.displayName.isNullOrBlank() &&
                        cand.photoCount > 0 &&
                        run {
                            val (a, b) = if (person.personUuid < cand.person.personUuid) {
                                person.personUuid to cand.person.personUuid
                            } else {
                                cand.person.personUuid to person.personUuid
                            }
                            (a to b) !in rejectedPairs
                        }
                }
                .mapNotNull { cand ->
                    val candCentroid = OnDeviceAnalyzer.jsonToFloatArray(cand.person.mobileCentroidJson)
                    if (OnDeviceAnalyzer.isValidFaceDescriptor(myCentroid) &&
                        OnDeviceAnalyzer.isValidFaceDescriptor(candCentroid)
                    ) {
                        val sim = OnDeviceAnalyzer.cosineSimilarity(myCentroid!!, candCentroid!!)
                        if (sim >= 0.93f) cand to sim else null
                    } else {
                        null
                    }
                }
                .maxByOrNull { it.second }
                ?.first
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = person.displayName ?: "Who is this?",
                    style = MaterialTheme.typography.titleLarge
                )
                val aliases = QueryParser.parseJsonStringList(person.aliasesJson)
                if (aliases.isNotEmpty()) {
                    Text(
                        text = "Also searched as: ${aliases.take(5).joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(
                onClick = { showEditorSheet = true },
                modifier = Modifier.testTag("edit_person_button")
            ) {
                Icon(Icons.Filled.Edit, contentDescription = "Edit name and relationship")
            }
            IconButton(onClick = { onHidePerson(person.id, !person.isIgnored) }) {
                Icon(Icons.Filled.VisibilityOff, contentDescription = "Hide person")
            }
        }

        // Lookalike confirmation card with durable "No, different person" rejection
        if (lookalikeCandidate != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Is this also ${person.displayName}? (${lookalikeCandidate.photoCount} photos)",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onMergeWith(person.id, lookalikeCandidate.person.id) }) {
                            Text("Yes, Merge")
                        }
                        OutlinedButton(onClick = { onRejectLookalike(person.personUuid, lookalikeCandidate.person.personUuid) }) {
                            Text("No, Different Person")
                        }
                    }
                }
            }
        }

        // Multi-date preview strip deduplicated by mediaId so multi-copy photos never appear twice
        val uniquePersonPhotos = remember(personPhotos) {
            personPhotos.distinctBy { it.item?.id ?: it.copy.mobileUri }
        }
        if (uniquePersonPhotos.isNotEmpty()) {
            Text(
                text = "Appearances (${uniquePersonPhotos.size})",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(uniquePersonPhotos, key = { it.item?.id ?: it.copy.mobileUri }) { entry ->
                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { entry.item?.id?.let(onOpenMedia) }
                    ) {
                        AsyncImage(
                            model = Uri.parse(entry.copy.mobileUri),
                            imageLoader = videoImageLoader,
                            contentDescription = "Photo of ${person.displayName ?: "person"}",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }

    if (showEditorSheet) {
        ModalBottomSheet(onDismissRequest = { showEditorSheet = false }) {
            PersonEditorSheetContent(
                initialName = person.displayName.orEmpty(),
                initialRelationship = person.relationship,
                initialIsSelf = person.isSelf,
                initialAliases = QueryParser.parseJsonStringList(person.aliasesJson),
                onSave = { name, rel, isSelf, aliases ->
                    onSavePerson(person.id, name, rel, isSelf, aliases)
                    showEditorSheet = false
                },
                onCancel = { showEditorSheet = false }
            )
        }
    }
}

@Composable
fun PersonEditorSheetContent(
    initialName: String,
    initialRelationship: String?,
    initialIsSelf: Boolean,
    initialAliases: List<String>,
    onSave: (name: String, relationship: String?, isSelf: Boolean, aliases: List<String>) -> Unit,
    onCancel: () -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    var selectedRel by remember { mutableStateOf(initialRelationship) }
    var isSelf by remember { mutableStateOf(initialIsSelf) }
    var aliasesText by remember { mutableStateOf(initialAliases.joinToString(", ")) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Name & Family Relationship",
            style = MaterialTheme.typography.titleLarge
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Display Name (e.g. Ananya, Rohan, Kabir)") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("person_name_input")
        )
        Text(
            text = "Relationship (auto-adds Hinglish & regional aliases)",
            style = MaterialTheme.typography.labelLarge
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(RelationshipRules.PRESETS.size) { idx ->
                val preset = RelationshipRules.PRESETS[idx]
                FilterChip(
                    selected = selectedRel == preset.key,
                    onClick = {
                        selectedRel = preset.key
                        isSelf = preset.isSelf
                        val merged = (aliasesText.split(",").map { it.trim() }.filter { it.isNotBlank() } + preset.defaultAliases).distinct()
                        aliasesText = merged.joinToString(", ")
                    },
                    label = { Text(preset.label) }
                )
            }
        }
        OutlinedTextField(
            value = aliasesText,
            onValueChange = { aliasesText = it },
            label = { Text("Also Known As (e.g. didi, sis, दीदी)") },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            Spacer(Modifier.width(8.dp))
            Button(
                enabled = name.isNotBlank(),
                onClick = {
                    val aliases = aliasesText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    onSave(name.trim(), selectedRel, isSelf, aliases)
                },
                modifier = Modifier.testTag("save_person_button")
            ) {
                Text("Save")
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
