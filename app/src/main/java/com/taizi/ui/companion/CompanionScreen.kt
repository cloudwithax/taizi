package com.taizi.ui.companion

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.taizi.R
import com.taizi.domain.model.Game
import com.taizi.domain.model.System
import com.taizi.ui.screens.CompanionFocus
import com.taizi.ui.screens.MainViewModel
import com.taizi.ui.screens.PlaceholderArt
import com.taizi.ui.theme.SystemAccent
import com.taizi.ui.theme.TaiziTheme
import com.taizi.ui.theme.accentFor
import com.taizi.ui.theme.imageFor

private val Ink = Color(0xFF0B0B10)

@Composable
fun CompanionScreen(viewModel: MainViewModel) {
    val focus by viewModel.companionFocus.collectAsState()
    TaiziTheme {
        Box(
            Modifier
                .fillMaxSize()
                .background(Ink)
        ) {
            AnimatedContent(
                targetState = focus,
                contentKey = {
                    when (it) {
                        CompanionFocus.Idle -> "idle"
                        is CompanionFocus.SystemFocus -> "s:" + it.system.id
                        is CompanionFocus.GameFocus -> "g:" + it.game.path
                    }
                },
                transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                label = "companion"
            ) { state ->
                when (state) {
                    CompanionFocus.Idle -> IdlePanel()
                    is CompanionFocus.SystemFocus -> SystemPanel(state.system)
                    is CompanionFocus.GameFocus -> GamePanel(state.game, state.system)
                }
            }
        }
    }
}

@Composable
private fun AccentWash(accent: SystemAccent) {
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0f to accent.secondary.copy(alpha = 0.55f),
                    0.6f to Ink
                )
            )
    )
}

@Composable
private fun IdlePanel() {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(R.drawable.icon),
            contentDescription = null,
            modifier = Modifier
                .size(96.dp)
                .clip(RoundedCornerShape(22.dp))
        )
        Spacer(Modifier.height(16.dp))
        Text("Taizi", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFF2F2F5))
    }
}

@Composable
private fun SystemPanel(system: System) {
    val accent = accentFor(system.id)
    Box(Modifier.fillMaxSize()) {
        AccentWash(accent)
        Column(
            Modifier
                .fillMaxSize()
                .padding(36.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val image = imageFor(system.id)
                when {
                    system.id == MainViewModel.FAVORITES_SYSTEM_ID -> Icon(
                        Icons.Filled.Favorite,
                        contentDescription = null,
                        tint = accent.primary,
                        modifier = Modifier.size(160.dp)
                    )
                    image != null -> AsyncImage(
                        model = image,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(
                system.name,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(6.dp))
            Text(
                listOfNotNull(
                    "${system.romCount} ${if (system.romCount == 1) "game" else "games"}",
                    system.emulatorType.takeIf { it.isNotBlank() }
                ).joinToString("  ·  "),
                fontSize = 16.sp,
                color = Color.White.copy(alpha = 0.72f)
            )
        }
    }
}

@Composable
private fun GamePanel(game: Game, system: System?) {
    val accent = accentFor(game.systemId)
    val meta = game.metadata
    Box(Modifier.fillMaxSize()) {
        AccentWash(accent)
        Row(
            Modifier
                .fillMaxSize()
                .padding(28.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(0.72f, matchHeightConstraintsFirst = true)
                    .clip(RoundedCornerShape(14.dp))
            ) {
                PlaceholderArt(title = game.displayName, accent = accent.primary)
                if (game.boxArtPath != null) {
                    AsyncImage(
                        model = game.boxArtPath,
                        contentDescription = game.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                Text(
                    system?.name ?: game.systemId,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accent.primary,
                    maxLines = 1
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    game.displayName,
                    fontSize = 26.sp,
                    lineHeight = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                val facts = listOfNotNull(
                    meta?.releaseDate?.take(4)?.takeIf { it.isNotBlank() },
                    meta?.genre?.takeIf { it.isNotBlank() },
                    meta?.players?.takeIf { it > 0 }?.let { if (it == 1) "1 player" else "$it players" }
                )
                if (facts.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        facts.joinToString("  ·  "),
                        fontSize = 14.sp,
                        color = Color.White.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val maker = meta?.developer ?: meta?.publisher
                if (!maker.isNullOrBlank()) {
                    Text(
                        maker,
                        fontSize = 14.sp,
                        color = Color.White.copy(alpha = 0.6f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    meta?.description?.takeIf { it.isNotBlank() } ?: "",
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val footer = listOfNotNull(
                    game.discs.size.takeIf { it > 1 }?.let { "$it discs" },
                    game.playCount.takeIf { it > 0 }?.let { "Played $it×" },
                    "Favorite".takeIf { game.favorite }
                )
                if (footer.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        footer.joinToString("  ·  "),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White.copy(alpha = 0.7f)
                    )
                }
            }
        }
    }
}
