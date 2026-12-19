package com.taizi.ui.screens

import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.taizi.domain.model.Game
import com.taizi.domain.model.GameMetadata
import com.taizi.ui.components.focusHighlight
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private enum class PickerMode {
    ROM_PATH,
    BOX_ART
}

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")

/**
 * Full game editor opened by holding down on a game card/row (touch or gamepad).
 * Lets the user edit the ROM file path, box art path, title, favorite flag, and
 * all metadata fields, or optionally auto-fill from ScreenScraper before saving.
 */
@Composable
fun EditGameDialog(
    game: Game,
    systemName: String,
    accent: Color,
    onSave: (Game) -> Unit,
    onScrape: (Game, (Result<Game?>) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember(game.path) { mutableStateOf(game.name) }
    var path by remember(game.path) { mutableStateOf(game.path) }
    var boxArtPath by remember(game.path) { mutableStateOf(game.boxArtPath.orEmpty()) }
    var favorite by remember(game.path) { mutableStateOf(game.favorite) }

    var genre by remember(game.path) { mutableStateOf(game.metadata?.genre.orEmpty()) }
    var releaseDate by remember(game.path) { mutableStateOf(game.metadata?.releaseDate.orEmpty()) }
    var developer by remember(game.path) { mutableStateOf(game.metadata?.developer.orEmpty()) }
    var publisher by remember(game.path) { mutableStateOf(game.metadata?.publisher.orEmpty()) }
    var players by remember(game.path) {
        mutableStateOf(game.metadata?.players?.toString().orEmpty())
    }
    var rating by remember(game.path) {
        mutableStateOf(
            game.metadata?.rating?.let { (it * 100f).roundToInt().coerceIn(0, 100).toString() }
                .orEmpty()
        )
    }
    var description by remember(game.path) { mutableStateOf(game.metadata?.description.orEmpty()) }

    var activePicker by remember { mutableStateOf<PickerMode?>(null) }
    var scraping by remember { mutableStateOf(false) }
    var scrapeStatus by remember { mutableStateOf<String?>(null) }

    val trimmedPath = path.trim()
    val pathFile = remember(trimmedPath) { File(trimmedPath) }
    val pathExists = trimmedPath.isNotEmpty() && pathFile.exists()

    val trimmedArt = boxArtPath.trim()
    val artExists = trimmedArt.isNotEmpty() && File(trimmedArt).exists()

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = accent,
        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
        focusedLabelColor = accent,
        cursorColor = accent
    )

    fun buildEditedGame(): Game {
        val parsedPlayers = players.trim().toIntOrNull()?.takeIf { it > 0 }
        val parsedRating = rating.trim().toFloatOrNull()?.let { raw ->
            // Accept either 0-100 percentages or 0.0-1.0 decimals.
            val normalized = if (raw > 1f) raw / 100f else raw
            normalized.coerceIn(0f, 1f)
        }
        val meta = GameMetadata(
            description = description.trim().ifEmpty { null },
            releaseDate = releaseDate.trim().ifEmpty { null },
            genre = genre.trim().ifEmpty { null },
            players = parsedPlayers,
            rating = parsedRating,
            developer = developer.trim().ifEmpty { null },
            publisher = publisher.trim().ifEmpty { null }
        ).takeIf {
            it.description != null || it.releaseDate != null || it.genre != null ||
                it.players != null || it.rating != null || it.developer != null ||
                it.publisher != null
        }
        return game.copy(
            path = trimmedPath.ifEmpty { game.path },
            name = name.trim().ifEmpty { game.name },
            favorite = favorite,
            boxArtPath = trimmedArt.ifEmpty { null },
            metadata = meta
        )
    }

    activePicker?.let { mode ->
        val startDir = when (mode) {
            PickerMode.ROM_PATH -> existingParentDir(trimmedPath)
            PickerMode.BOX_ART -> existingParentDir(trimmedArt.ifEmpty { trimmedPath })
        }
        GameFilePickerDialog(
            title = if (mode == PickerMode.ROM_PATH) "Choose ROM file" else "Choose box art image",
            initialDir = startDir,
            accent = accent,
            allowedExtensions = if (mode == PickerMode.BOX_ART) IMAGE_EXTENSIONS else null,
            allowSelectFolder = mode == PickerMode.ROM_PATH,
            onSelect = { selected ->
                when (mode) {
                    PickerMode.ROM_PATH -> path = selected
                    PickerMode.BOX_ART -> boxArtPath = selected
                }
                activePicker = null
            },
            onDismiss = { activePicker = null }
        )
        return
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 640.dp)
                .fillMaxHeight(0.9f)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(18.dp)
                )
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 50.dp, height = 68.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        PlaceholderArt(
                            title = name.ifBlank { game.displayName },
                            accent = accent,
                            letterSize = 22.sp
                        )
                        if (artExists) {
                            AsyncImage(
                                model = trimmedArt,
                                contentDescription = name,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                                filterQuality = FilterQuality.Low
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Edit Game",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = systemName,
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (game.playCount > 0) {
                            Text(
                                text = "Played ${game.playCount}×",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = accent.copy(alpha = 0.16f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .focusHighlight(shape = RoundedCornerShape(10.dp), accent = accent)
                            .clickable(enabled = !scraping) {
                                scraping = true
                                scrapeStatus = null
                                onScrape(buildEditedGame()) { result ->
                                    scraping = false
                                    result.fold(
                                        onSuccess = { scraped ->
                                            if (scraped == null) {
                                                scrapeStatus = "No match found on ScreenScraper"
                                            } else {
                                                name = scraped.name
                                                if (!scraped.boxArtPath.isNullOrBlank()) {
                                                    boxArtPath = scraped.boxArtPath
                                                }
                                                scraped.metadata?.let { m ->
                                                    if (!m.genre.isNullOrBlank()) genre = m.genre
                                                    if (!m.releaseDate.isNullOrBlank()) releaseDate = m.releaseDate
                                                    if (!m.developer.isNullOrBlank()) developer = m.developer
                                                    if (!m.publisher.isNullOrBlank()) publisher = m.publisher
                                                    if (m.players != null) players = m.players.toString()
                                                    if (m.rating != null) {
                                                        rating = (m.rating * 100f).roundToInt()
                                                            .coerceIn(0, 100).toString()
                                                    }
                                                    if (!m.description.isNullOrBlank()) description = m.description
                                                }
                                                scrapeStatus = "Metadata loaded — tap Save to keep"
                                            }
                                        },
                                        onFailure = {
                                            scrapeStatus = it.message ?: "Scrape failed"
                                        }
                                    )
                                }
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (scraping) {
                                CircularProgressIndicator(
                                    color = accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(14.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.AutoAwesome,
                                    contentDescription = "Scrape metadata",
                                    tint = accent,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (scraping) "Scraping…" else "Scrape",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = accent
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    IconButton(
                        onClick = { favorite = !favorite },
                        modifier = Modifier
                            .size(38.dp)
                            .focusHighlight(shape = CircleShape, accent = accent)
                    ) {
                        Icon(
                            imageVector = if (favorite) Icons.Filled.Favorite
                            else Icons.Outlined.FavoriteBorder,
                            contentDescription = "Favorite",
                            tint = if (favorite) accent else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                scrapeStatus?.let { status ->
                    Text(
                        text = status,
                        style = MaterialTheme.typography.labelSmall,
                        color = accent,
                        modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 8.dp)
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                // Form
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Title") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )

                    SectionHeader("FILE & ARTWORK")

                    // ROM File Path
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = path,
                                onValueChange = { path = it },
                                label = { Text("ROM File Path") },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                shape = RoundedCornerShape(12.dp),
                                colors = fieldColors,
                                modifier = Modifier.weight(1f)
                            )
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .size(52.dp)
                                    .focusHighlight(shape = RoundedCornerShape(12.dp), accent = accent)
                            ) {
                                IconButton(onClick = { activePicker = PickerMode.ROM_PATH }) {
                                    Icon(
                                        imageVector = Icons.Filled.FolderOpen,
                                        contentDescription = "Browse ROM path",
                                        tint = accent
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        if (pathExists) {
                            val detail = if (pathFile.isDirectory) "Folder"
                            else formatFileSize(pathFile.length())
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "File not found at this path",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }

                    // Box Art Path
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = boxArtPath,
                            onValueChange = { boxArtPath = it },
                            label = { Text("Box Art Path") },
                            placeholder = { Text("Optional image path") },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            trailingIcon = if (boxArtPath.isNotEmpty()) {
                                {
                                    IconButton(onClick = { boxArtPath = "" }) {
                                        Icon(
                                            imageVector = Icons.Filled.Clear,
                                            contentDescription = "Clear box art"
                                        )
                                    }
                                }
                            } else null,
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .size(52.dp)
                                .focusHighlight(shape = RoundedCornerShape(12.dp), accent = accent)
                        ) {
                            IconButton(onClick = { activePicker = PickerMode.BOX_ART }) {
                                Icon(
                                    imageVector = Icons.Filled.Image,
                                    contentDescription = "Browse box art",
                                    tint = accent
                                )
                            }
                        }
                    }

                    SectionHeader("METADATA")

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = genre,
                            onValueChange = { genre = it },
                            label = { Text("Genre") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = releaseDate,
                            onValueChange = { releaseDate = it },
                            label = { Text("Release Date") },
                            placeholder = { Text("YYYY-MM-DD") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = developer,
                            onValueChange = { developer = it },
                            label = { Text("Developer") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = publisher,
                            onValueChange = { publisher = it },
                            label = { Text("Publisher") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = players,
                            onValueChange = { input ->
                                players = input.filter { it.isDigit() }.take(3)
                            },
                            label = { Text("Players") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = rating,
                            onValueChange = { input ->
                                rating = input.filter { it.isDigit() || it == '.' }.take(5)
                            },
                            label = { Text("Rating (0–100)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            shape = RoundedCornerShape(12.dp),
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text("Description") },
                        minLines = 3,
                        maxLines = 6,
                        shape = RoundedCornerShape(12.dp),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                // Footer buttons
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.focusHighlight(shape = RoundedCornerShape(10.dp))
                    ) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Button(
                        onClick = { onSave(buildEditedGame()) },
                        enabled = trimmedPath.isNotEmpty(),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accent,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.focusHighlight(
                            shape = RoundedCornerShape(10.dp),
                            accent = Color.White
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.5.sp
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun GameFilePickerDialog(
    title: String,
    initialDir: String,
    accent: Color,
    allowedExtensions: Set<String>?,
    allowSelectFolder: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var currentDir by remember(initialDir) { mutableStateOf(initialDir) }

    val entries = remember(currentDir, allowedExtensions) {
        val dir = File(currentDir)
        if (!dir.exists() || !dir.isDirectory) {
            emptyList()
        } else {
            val all = dir.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
            val dirs = all.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
            val files = all.filter { file ->
                file.isFile && (allowedExtensions == null ||
                    file.extension.lowercase() in allowedExtensions)
            }.sortedBy { it.name.lowercase() }
            dirs + files
        }
    }

    val parentDir = remember(currentDir) {
        val parent = File(currentDir).parentFile
        if (parent != null && parent.canRead()) parent else null
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 640.dp)
                .fillMaxHeight(0.88f)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(18.dp)
                )
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontWeight = FontWeight.Bold
                            ),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = currentDir,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (allowSelectFolder) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { onSelect(currentDir) },
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accent,
                                contentColor = Color.White
                            )
                        ) {
                            Text("Use folder", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (parentDir != null) {
                        item(key = "__parent__") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusHighlight(shape = RoundedCornerShape(8.dp), accent = accent)
                                    .clickable { currentDir = parentDir.absolutePath }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Parent folder",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = "..",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (entries.isEmpty()) {
                        item(key = "__empty__") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "No matching files here",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    items(entries, key = { it.absolutePath }) { file ->
                        val isDir = file.isDirectory
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusHighlight(shape = RoundedCornerShape(8.dp), accent = accent)
                                .clickable {
                                    if (isDir) currentDir = file.absolutePath
                                    else onSelect(file.absolutePath)
                                }
                                .padding(horizontal = 16.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (isDir) Icons.Filled.Folder
                                else Icons.AutoMirrored.Filled.InsertDriveFile,
                                contentDescription = null,
                                tint = if (isDir) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!isDir) {
                                    Text(
                                        text = formatFileSize(file.length()),
                                        style = MaterialTheme.typography.labelSmall,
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
}

private fun existingParentDir(path: String): String {
    if (path.isNotBlank()) {
        val f = File(path)
        if (f.isDirectory && f.canRead()) return f.absolutePath
        var p = f.parentFile
        while (p != null) {
            if (p.exists() && p.isDirectory && p.canRead()) return p.absolutePath
            p = p.parentFile
        }
    }
    val ext = Environment.getExternalStorageDirectory()
    return if (ext.exists() && ext.canRead()) ext.absolutePath else "/storage/emulated/0"
}

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}
