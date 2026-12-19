package com.taizi.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.taizi.domain.model.Game
import com.taizi.domain.model.LibraryLayout
import com.taizi.domain.model.PlayerIssue
import com.taizi.domain.model.System
import com.taizi.ui.components.focusHighlight
import com.taizi.ui.components.layoutIcon
import com.taizi.ui.theme.accentFor
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GameListScreen(
    systemId: String,
    viewModel: MainViewModel,
    onGameClick: (Game) -> Unit,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val system = remember(uiState, systemId) { viewModel.getSystemById(systemId) }
    val games = remember(uiState, systemId) { viewModel.getGamesForSystem(systemId) }
    val accent = accentFor(systemId)

    // Favorites is a virtual system; the guard belongs to a real console.
    val nowPlayingSystems by viewModel.nowPlayingSystems.collectAsState()
    val supportsNowPlaying = systemId != MainViewModel.FAVORITES_SYSTEM_ID
    val nowPlayingEnabled = systemId in nowPlayingSystems

    var searchQuery by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var showFavoritesOnly by remember { mutableStateOf(false) }
    var randomPick by remember { mutableStateOf<Game?>(null) }
    var editingGame by remember { mutableStateOf<Game?>(null) }
    var playerPickerOpen by remember { mutableStateOf(false) }
    val layout by viewModel.gamesLayout.collectAsState()
    val players by viewModel.playersForSystem.collectAsState()
    val installedApps by viewModel.installedApps.collectAsState()

    // Re-check on entry so the warning is accurate even if an emulator was
    // removed while Taizi stayed in the foreground.
    LaunchedEffect(systemId) { viewModel.auditPlayers() }
    val playerIssues by viewModel.playerIssues.collectAsState()
    val playerIssue = playerIssues.find { it.systemId == systemId }

    if (playerPickerOpen && system != null) {
        PlayerPickerDialog(
            system = system,
            players = players,
            installedApps = installedApps,
            onSelect = {
                viewModel.setSystemPlayer(system.id, it)
                playerPickerOpen = false
            },
            onUseDefault = {
                viewModel.resetSystemPlayer(system.id)
                playerPickerOpen = false
            },
            onAddCustom = {
                viewModel.addCustomPlayer(system.id, it)
                playerPickerOpen = false
            },
            onRemoveCustom = {
                viewModel.removeCustomPlayer(system.id, it)
            },
            onOpenCustomPicker = {
                viewModel.loadInstalledApps()
            },
            onDismiss = { playerPickerOpen = false }
        )
    }

    val filteredGames = remember(games, searchQuery, showFavoritesOnly) {
        games.filter { game ->
            val matchesSearch = searchQuery.isBlank() ||
                    game.name.contains(searchQuery, ignoreCase = true)
            val matchesFavorite = if (showFavoritesOnly) game.favorite else true
            matchesSearch && matchesFavorite
        }
    }

    val (initIndex, initOffset) = viewModel.getGameListScroll(systemId)
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = initIndex,
        initialFirstVisibleItemScrollOffset = initOffset
    )
    LaunchedEffect(systemId) {
        snapshotFlow {
            gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
        }.collect { (i, off) -> viewModel.setGameListScroll(systemId, i, off) }
    }

    val coroutineScope = rememberCoroutineScope()
    val gridFocusRequester = remember { FocusRequester() }
    var focusedIndex by remember(systemId) { mutableIntStateOf(initIndex) }
    LaunchedEffect(filteredGames.size) {
        if (focusedIndex >= filteredGames.size) {
            focusedIndex = (filteredGames.size - 1).coerceAtLeast(0)
        }
    }
    LaunchedEffect(systemId) {
        if (filteredGames.isNotEmpty()) {
            try { gridFocusRequester.requestFocus() } catch (_: Throwable) { }
        }
    }
    // The Now Playing guard or edit dialog takes focus while it's up; hand it
    // back to the grid so the d-pad keeps working afterwards.
    val guardUp by viewModel.nowPlaying.collectAsState()
    LaunchedEffect(guardUp == null, editingGame == null) {
        if (guardUp == null && editingGame == null && filteredGames.isNotEmpty()) {
            try { gridFocusRequester.requestFocus() } catch (_: Throwable) { }
        }
    }

    editingGame?.let { target ->
        val targetSystemName = remember(uiState, target.systemId) {
            viewModel.getSystemById(target.systemId)?.name ?: system?.name ?: target.systemId
        }
        EditGameDialog(
            game = target,
            systemName = targetSystemName,
            accent = accentFor(target.systemId).primary,
            onSave = { updated ->
                viewModel.updateGame(target.path, target.systemId, updated)
                editingGame = null
            },
            onScrape = { draft, callback ->
                viewModel.scrapeSingleGame(draft, callback)
            },
            onDismiss = { editingGame = null }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        SystemBanner(
            systemName = system?.name ?: "Games",
            systemPath = system?.path ?: "",
            visibleCount = filteredGames.size,
            totalCount = games.size,
            accentPrimary = accent.primary,
            accentSecondary = accent.secondary,
            showFavoritesOnly = showFavoritesOnly,
            searchOpen = searchOpen,
            layout = layout,
            onLayoutClick = {
                viewModel.setGamesLayout(
                    if (layout == LibraryLayout.LIST) LibraryLayout.GRID else LibraryLayout.LIST
                )
            },
            showNowPlayingToggle = supportsNowPlaying,
            nowPlayingEnabled = nowPlayingEnabled,
            showPlayerButton = supportsNowPlaying,
            onPlayerClick = {
                system?.let { viewModel.refreshPlayersFor(it.id) }
                playerPickerOpen = true
            },
            onToggleNowPlaying = {
                viewModel.setNowPlayingEnabled(systemId, !nowPlayingEnabled)
            },
            onBack = onBack,
            onToggleSearch = { searchOpen = !searchOpen; if (!searchOpen) searchQuery = "" },
            onToggleFavorites = { showFavoritesOnly = !showFavoritesOnly },
            onRandomClick = {
                if (games.isNotEmpty()) {
                    randomPick = games.random()
                }
            }
        )

        playerIssue?.let { issue ->
            PlayerWarningBar(
                issue = issue,
                onChoosePlayer = {
                    viewModel.refreshPlayersFor(systemId)
                    playerPickerOpen = true
                }
            )
        }

        randomPick?.let { picked ->
            RandomGameDialog(
                game = picked,
                accent = accent.primary,
                onPlay = {
                    randomPick = null
                    onGameClick(picked)
                },
                onDismiss = { randomPick = null }
            )
        }

        if (searchOpen) {
            Spacer(modifier = Modifier.height(12.dp))
            SearchField(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                accent = accent.primary
            )
        }

        if (filteredGames.isEmpty()) {
            EmptyGames(hasQuery = searchQuery.isNotBlank() || showFavoritesOnly)
            return@Column
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            // Size the grid to the space left under the banner: always a clean
            // 5 x 2 page (10 games), so a second row is never half cut off.
            // The list is the same grid with one column of rows.
            val isList = layout == LibraryLayout.LIST
            val columnCount = if (isList) 1 else 5
            val rowCount = 2
            val gap = if (isList) 8.dp else 14.dp
            val edge = 16.dp
            val cardHeight = (
                (maxHeight - edge * 2 - gap * (rowCount - 1)) / rowCount
            ).coerceAtLeast(72.dp)

            var confirmHoldJob by remember { mutableStateOf<Job?>(null) }
            var confirmHoldTriggered by remember { mutableStateOf(false) }
            var confirmHeldGame by remember { mutableStateOf<Game?>(null) }

            LazyVerticalGrid(
                columns = GridCells.Fixed(columnCount),
                state = gridState,
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(gridFocusRequester)
                    .focusable()
                    .onKeyEvent { event ->
                        if (filteredGames.isEmpty()) return@onKeyEvent false
                        val isConfirmKey = event.key == Key.Enter ||
                            event.key == Key.NumPadEnter ||
                            event.key == Key.DirectionCenter ||
                            event.key == Key.ButtonA
                        if (isConfirmKey) {
                            when (event.type) {
                                KeyEventType.KeyDown -> {
                                    if (event.nativeKeyEvent.repeatCount == 0) {
                                        val curr = focusedIndex.coerceIn(0, filteredGames.size - 1)
                                        confirmHoldTriggered = false
                                        confirmHeldGame = filteredGames[curr]
                                        confirmHoldJob?.cancel()
                                        confirmHoldJob = coroutineScope.launch {
                                            delay(450L)
                                            confirmHoldTriggered = true
                                            editingGame = confirmHeldGame
                                        }
                                    }
                                    return@onKeyEvent true
                                }
                                KeyEventType.KeyUp -> {
                                    confirmHoldJob?.cancel()
                                    confirmHoldJob = null
                                    val gameToLaunch = if (!confirmHoldTriggered) confirmHeldGame else null
                                    confirmHeldGame = null
                                    confirmHoldTriggered = false
                                    if (gameToLaunch != null) onGameClick(gameToLaunch)
                                    return@onKeyEvent true
                                }
                                else -> return@onKeyEvent false
                            }
                        }

                        if (event.type != KeyEventType.KeyDown) {
                            return@onKeyEvent false
                        }
                        confirmHoldJob?.cancel()
                        confirmHoldJob = null
                        confirmHeldGame = null
                        confirmHoldTriggered = false
                        val curr = focusedIndex.coerceIn(0, filteredGames.size - 1)
                        val target = when (event.key) {
                            Key.DirectionDown ->
                                (curr + columnCount).coerceAtMost(filteredGames.size - 1)
                            Key.DirectionUp ->
                                (curr - columnCount).coerceAtLeast(0)
                            Key.DirectionRight -> {
                                val n = curr + 1
                                if (n >= filteredGames.size || n / columnCount != curr / columnCount) curr
                                else n
                            }
                            Key.DirectionLeft -> {
                                val p = curr - 1
                                if (p < 0 || p / columnCount != curr / columnCount) curr else p
                            }
                            else -> return@onKeyEvent false
                        }
                        if (target != curr) {
                            focusedIndex = target
                            coroutineScope.launch {
                                // Keep the selection on screen: scroll whenever the
                                // target isn't fully inside the viewport, not just
                                // when it's outside the visible index range.
                                val layout = gridState.layoutInfo
                                val item = layout.visibleItemsInfo.firstOrNull { it.index == target }
                                val fullyVisible = item != null &&
                                    item.offset.y >= layout.viewportStartOffset &&
                                    item.offset.y + item.size.height <= layout.viewportEndOffset
                                if (!fullyVisible) {
                                    gridState.animateScrollToItem(target)
                                }
                            }
                        }
                        true
                    },
                verticalArrangement = Arrangement.spacedBy(gap),
                horizontalArrangement = Arrangement.spacedBy(gap),
                contentPadding = PaddingValues(horizontal = edge, vertical = edge)
            ) {
                itemsIndexed(filteredGames, key = { _, game -> game.path }) { index, game ->
                    if (isList) GameRow(
                        game = game,
                        accent = accent.primary,
                        isFocused = index == focusedIndex,
                        onClick = { onGameClick(game) },
                        onLongClick = { editingGame = game },
                        onFavoriteClick = { viewModel.toggleFavorite(game.path, !game.favorite) }
                    ) else GameCard(
                        game = game,
                        accent = accent.primary,
                        isFocused = index == focusedIndex,
                        onClick = { onGameClick(game) },
                        onLongClick = { editingGame = game },
                        onFavoriteClick = { viewModel.toggleFavorite(game.path, !game.favorite) },
                        cardHeight = cardHeight
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemBanner(
    systemName: String,
    systemPath: String,
    visibleCount: Int,
    totalCount: Int,
    accentPrimary: Color,
    accentSecondary: Color,
    showFavoritesOnly: Boolean,
    searchOpen: Boolean,
    layout: LibraryLayout,
    onLayoutClick: () -> Unit,
    showNowPlayingToggle: Boolean,
    nowPlayingEnabled: Boolean,
    showPlayerButton: Boolean,
    onPlayerClick: () -> Unit,
    onToggleNowPlaying: () -> Unit,
    onBack: () -> Unit,
    onToggleSearch: () -> Unit,
    onToggleFavorites: () -> Unit,
    onRandomClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.horizontalGradient(
                    colors = listOf(accentSecondary, MaterialTheme.colorScheme.background)
                )
            )
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RoundIconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = systemName,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.ExtraBold
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(
                            if (visibleCount == totalCount) "$totalCount games"
                            else "$visibleCount of $totalCount"
                        )
                        if (systemPath.isNotBlank()) {
                            append(" · ")
                            append(systemPath)
                        }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (showNowPlayingToggle) {
                NowPlayingChip(
                    enabled = nowPlayingEnabled,
                    accent = accentPrimary,
                    onClick = onToggleNowPlaying
                )
                Spacer(modifier = Modifier.width(10.dp))
            }
            if (showPlayerButton) {
                RoundIconButton(onClick = onPlayerClick) {
                    Icon(
                        imageVector = Icons.Filled.SportsEsports,
                        contentDescription = "Choose player",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }
            RoundIconButton(
                onClick = onToggleFavorites,
                highlightColor = if (showFavoritesOnly) accentPrimary else null
            ) {
                Icon(
                    imageVector = if (showFavoritesOnly) Icons.Filled.Favorite
                    else Icons.Outlined.FavoriteBorder,
                    contentDescription = "Favorites",
                    tint = if (showFavoritesOnly) Color.White
                    else MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            RoundIconButton(onClick = onRandomClick) {
                Icon(
                    imageVector = Icons.Filled.Shuffle,
                    contentDescription = "Random",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            RoundIconButton(onClick = onLayoutClick) {
                Icon(
                    imageVector = layoutIcon(layout),
                    contentDescription = "Change layout",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            RoundIconButton(
                onClick = onToggleSearch,
                highlightColor = if (searchOpen) accentPrimary else null
            ) {
                Icon(
                    imageVector = Icons.Filled.Search,
                    contentDescription = "Search",
                    tint = if (searchOpen) Color.White
                    else MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/**
 * Opt-in per console: when on, launching a game raises the Now Playing guard so
 * a dual-screen device's second panel can't be tapped by accident.
 */
@Composable
private fun NowPlayingChip(
    enabled: Boolean,
    accent: Color,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    Surface(
        shape = shape,
        color = if (enabled) accent.copy(alpha = 0.20f) else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .border(
                width = 1.dp,
                color = if (enabled) accent else MaterialTheme.colorScheme.outline,
                shape = shape
            )
            .focusHighlight(shape = shape, accent = accent)
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (enabled) Icons.Filled.Lock else Icons.Outlined.LockOpen,
                contentDescription = null,
                tint = if (enabled) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Now Playing screen",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (enabled) "ON" else "OFF",
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.sp
                ),
                color = if (enabled) accent else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RoundIconButton(
    onClick: () -> Unit,
    highlightColor: Color? = null,
    content: @Composable () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = highlightColor ?: MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .size(40.dp)
            .focusHighlight(shape = CircleShape)
    ) {
        IconButton(onClick = onClick) { content() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    accent: Color
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        placeholder = { Text("Search games") },
        leadingIcon = {
            Icon(Icons.Filled.Search, contentDescription = null)
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Filled.Clear, contentDescription = "Clear")
                }
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = accent,
            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
            cursorColor = accent
        )
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GameCard(
    game: Game,
    accent: Color,
    onClick: () -> Unit,
    onFavoriteClick: (Boolean) -> Unit,
    onLongClick: () -> Unit = {},
    isFocused: Boolean = false,
    cardHeight: Dp? = null
) {
    val haptic = LocalHapticFeedback.current
    val focusScale by animateFloatAsState(
        targetValue = if (isFocused) 1.04f else 1f,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "cardFocusScale"
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = focusScale; scaleY = focusScale }
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (isFocused) Modifier.border(2.dp, accent, RoundedCornerShape(14.dp))
                else Modifier.focusHighlight(shape = RoundedCornerShape(14.dp), accent = accent)
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }
            )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (cardHeight != null) Modifier.height(cardHeight)
                    else Modifier.aspectRatio(0.72f)
                )
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
        ) {
            PlaceholderArt(title = game.displayName, accent = accent)
            if (game.boxArtPath != null) {
                AsyncImage(
                    model = game.boxArtPath,
                    contentDescription = game.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.Low
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(72.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.85f)
                                )
                            )
                        )
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (game.isMultiDisc) {
                    Chip(text = "${game.discs.size} DISCS", background = accent)
                } else {
                    Spacer(modifier = Modifier.size(0.dp))
                }
                IconButton(
                    onClick = { onFavoriteClick(!game.favorite) },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = if (game.favorite) Icons.Filled.Favorite
                        else Icons.Outlined.FavoriteBorder,
                        contentDescription = "Favorite",
                        tint = if (game.favorite) accent else Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = game.displayName,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.Bold
                    ),
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (game.playCount > 0) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Played ${game.playCount}×",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.8f)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GameRow(
    game: Game,
    accent: Color,
    onClick: () -> Unit,
    onFavoriteClick: (Boolean) -> Unit,
    onLongClick: () -> Unit = {},
    isFocused: Boolean = false
) {
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(shape)
            .background(
                if (isFocused) accent.copy(alpha = 0.22f)
                else MaterialTheme.colorScheme.surface
            )
            .then(if (isFocused) Modifier.border(2.dp, accent, shape) else Modifier)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .aspectRatio(0.72f)
                .clip(RoundedCornerShape(6.dp))
        ) {
            PlaceholderArt(title = game.displayName, accent = accent, letterSize = 20.sp)
            if (game.boxArtPath != null) {
                AsyncImage(
                    model = game.boxArtPath,
                    contentDescription = game.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.Low
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = game.displayName,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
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
        if (game.isMultiDisc) {
            Chip(text = "${game.discs.size} DISCS", background = accent)
            Spacer(modifier = Modifier.width(8.dp))
        }
        IconButton(
            onClick = { onFavoriteClick(!game.favorite) },
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = if (game.favorite) Icons.Filled.Favorite
                else Icons.Outlined.FavoriteBorder,
                contentDescription = "Favorite",
                tint = if (game.favorite) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun Chip(text: String, background: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = background
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            ),
            color = Color.White
        )
    }
}

@Composable
internal fun PlaceholderArt(title: String, accent: Color, letterSize: TextUnit = 56.sp) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(accent.copy(alpha = 0.55f), Color(0xFF0B0B10))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = title.take(1).uppercase(),
            fontSize = letterSize,
            fontWeight = FontWeight.ExtraBold,
            color = Color.White.copy(alpha = 0.9f)
        )
    }
}

/**
 * Sits under the banner when this platform's player is gone or was never found.
 * Without it the only symptom is a game tap that silently does nothing.
 */
@Composable
private fun PlayerWarningBar(
    issue: PlayerIssue,
    onChoosePlayer: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (issue.missingPackage != null) {
                        "${issue.missingLabel} isn't installed any more"
                    } else {
                        "No player set for this platform"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = issue.replacement?.let { "Games won't launch. ${it.displayLabel} is available." }
                        ?: "Games won't launch until a supported emulator is installed.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(onClick = onChoosePlayer) {
                Text(
                    text = "Choose",
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontSize = 13.sp
                )
            }
        }
    }
}

@Composable
private fun EmptyGames(hasQuery: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = if (hasQuery) "No matches" else "No games yet",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = if (hasQuery) "Try a different filter."
            else "Drop ROMs into this system's folder and rescan.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RandomGameDialog(
    game: Game,
    accent: Color,
    onPlay: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Random pick") },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 140.dp, height = 180.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    if (game.boxArtPath != null) {
                        AsyncImage(
                            model = game.boxArtPath,
                            contentDescription = game.name,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                            filterQuality = FilterQuality.Low
                        )
                    } else {
                        PlaceholderArt(title = game.displayName, accent = accent)
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = game.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onPlay) { Text("Play") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
