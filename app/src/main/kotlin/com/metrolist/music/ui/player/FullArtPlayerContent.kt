package com.metrolist.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.blur
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import com.metrolist.music.ui.icons.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.core.tween
import coil3.compose.AsyncImage
import com.metrolist.music.R
import com.metrolist.music.constants.PlayerButtonShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.media3.common.PlaybackException
import com.metrolist.music.constants.PlayerFadeStyle

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun SmallIcon(
    res: Int,
    tint: Color,
    alpha: Float = 1f,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(res), null, tint = tint.copy(alpha = if (enabled) alpha else 0.35f))
    }
}

@Composable
private fun FilledSmall(
    res: Int,
    container: Color,
    content: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = container, contentColor = content),
        modifier = Modifier.size(42.dp),
    ) {
        Icon(painterResource(res), null, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun BareButton(
    res: Int,
    tint: Color,
    iconSize: Dp,
    boxSize: Dp,
    onClick: () -> Unit,
    holdToSmoothSkip: Boolean = false,
    isBuffering: Boolean = false,
    enabled: Boolean = true,
) {
    val effectiveTint = tint.copy(alpha = if (enabled) tint.alpha else 0.35f)
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(boxSize).then(if (holdToSmoothSkip && enabled) Modifier.smoothSkipOnHold() else Modifier),
    ) {
        PlayPauseButtonContentWithBuffer(
            iconRes = res,
            iconSize = iconSize,
            iconTint = effectiveTint,
            isBuffering = isBuffering,
            indicatorColor = effectiveTint,
            showIconWhileBuffering = true,
        )
    }
}

@Composable
private fun RoundFilled(
    res: Int,
    container: Color,
    content: Color,
    boxSize: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
    holdToSmoothSkip: Boolean = false,
    isBuffering: Boolean = false,
    enabled: Boolean = true,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = container, contentColor = content),
        modifier = Modifier.size(boxSize).then(if (holdToSmoothSkip && enabled) Modifier.smoothSkipOnHold() else Modifier),
    ) {
        PlayPauseButtonContentWithBuffer(
            iconRes = res,
            iconSize = iconSize,
            iconTint = LocalContentColor.current,
            isBuffering = isBuffering,
            indicatorColor = LocalContentColor.current,
            showIconWhileBuffering = true,
        )
    }
}

@Composable
private fun BoxScope.FullArtBackdrop(
    artworkUrl: String?,
    fadeStyle: PlayerFadeStyle,
    title: String,
    artist: String,
    isPlaying: Boolean,
    showCanvas: Boolean = true,
) {
    if (fadeStyle == PlayerFadeStyle.TRANSLUCENT) {
        AsyncImage(
            model = artworkUrl, contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().blur(60.dp),
        )
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.72f)
            .align(Alignment.TopCenter)
            .clipToBounds()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.verticalGradient(0.55f to Color.Black, 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        AsyncImage(
            model = artworkUrl, contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (showCanvas) {
            CanvasArtworkOverlay(
                title = title,
                artist = artist,
                isPlaying = isPlaying,
                modifier = Modifier.fillMaxSize(),
                crop = true,
                allowSpotify = true,
            )
        }
    }
}

@Composable
fun FullArtPlayerContent(
    artworkUrl: String?,
    title: String,
    artist: String,
    isPlaying: Boolean,
    isFavorite: Boolean,
    position: Long,
    duration: Long,
    buttonShape: PlayerButtonShape,
    appleButtonColor: Color = Color.Unspecified,
    fadeStyle: PlayerFadeStyle = PlayerFadeStyle.TRANSLUCENT,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onFavorite: () -> Unit,
    onMore: () -> Unit,
    onLyrics: () -> Unit,
    onQueue: () -> Unit,
    onSleepTimer: () -> Unit = {},
    sleepTimerActive: Boolean = false,
    onShuffle: () -> Unit = {},
    onRepeat: () -> Unit = {},
    textColor: Color,
    buttonColor: Color,
    iconColor: Color,
    sideButtonColor: Color,
    sideIconColor: Color,
    seekBar: @Composable () -> Unit,
    showArt: Boolean = true,
    showLyrics: Boolean = false,
    isFullScreen: Boolean = false,
    onFullScreen: () -> Unit = {},
    queueProgress: () -> Float = { 0f },
    modifier: Modifier = Modifier,
    overlay: @Composable BoxScope.() -> Unit = {},
    isBuffering: Boolean = false,
    canSkipPrevious: Boolean = true,
    canSkipNext: Boolean = true,
    isListenTogetherGuest: Boolean = false,
    isEnded: Boolean = false,
    playbackError: PlaybackException? = null,
    onRetry: () -> Unit = {},
) {
    val total = duration.coerceAtLeast(1L)
    val favRes = if (isFavorite) R.drawable.favorite else R.drawable.favorite_border
    val playRes =
        when {
            isEnded -> R.drawable.replay
            isPlaying -> R.drawable.nm_pause
            else -> R.drawable.nm_play_arrow
        }

    // Every song change fades the old art into the new one. The old art is worked
    // out during composition so it is on screen in the first frame of the new song.
    val artRef = remember { object { var last: String? = artworkUrl } }
    val fadeFromArt = remember(artworkUrl) {
        val oldArt = artRef.last
        if (oldArt != null && oldArt != artworkUrl) oldArt else null
    }
    val artFadeAlpha = remember(artworkUrl) { Animatable(if (fadeFromArt != null) 1f else 0f) }
    var artFadeDone by remember(artworkUrl) { mutableStateOf(false) }
    LaunchedEffect(artworkUrl) {
        artRef.last = artworkUrl
        if (fadeFromArt != null) {
            artFadeAlpha.animateTo(0f, tween(500))
            artFadeDone = true
        }
    }

    // The live artwork (canvas video included) is blurred and dimmed in place when lyrics or the queue open.
    val lyricsBackdrop = animateFloatAsState(if (showLyrics) 1f else 0f, tween(300), label = "lyricsBackdrop")
    val backdrop = { maxOf(lyricsBackdrop.value, queueProgress().coerceIn(0f, 1f)) }
    // Density lookup is hoisted out of the graphicsLayer block, and the RenderEffect is reused
    // while the animated radius is unchanged. Plain holder (no snapshot state) so it is safe to
    // write from a draw-phase lambda.
    val blurRadiusPx = with(LocalDensity.current) { 24.dp.toPx() }
    val blurCache = remember { object { var radius = Float.NaN; var effect: RenderEffect? = null } }

    // 全屏由点击屏幕空白/背景切换：非全屏时点一下进入，全屏时点一下切回播控界面。
    // The lyrics overlay sits on top of this box and consumes its own taps, so only
    // genuinely empty areas reach here.
    Box(
        modifier
            .fillMaxSize()
            .pointerInput(isFullScreen) {
                detectTapGestures(onTap = { onFullScreen() })
            },
    ) {
        if (showArt) {
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    val amount = backdrop()
                    renderEffect = if (amount > 0f && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        val radius = blurRadiusPx * amount
                        if (radius != blurCache.radius) {
                            blurCache.radius = radius
                            blurCache.effect = BlurEffect(radius, radius, TileMode.Clamp)
                        }
                        blurCache.effect
                    } else {
                        null
                    }
                },
            ) {
                FullArtBackdrop(artworkUrl, fadeStyle, title, artist, isPlaying)
                if (fadeFromArt != null && !artFadeDone) {
                    Box(Modifier.fillMaxSize().graphicsLayer { alpha = artFadeAlpha.value }) {
                        FullArtBackdrop(fadeFromArt, fadeStyle, title, artist, isPlaying, showCanvas = false)
                    }
                }
            }
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = queueProgress().coerceIn(0f, 1f) }
                    .background(Color.Black.copy(alpha = 0.55f)),
            )
        }

        // The lyrics overlay fades out as the queue opens, so it does not sit sharp on top of the blurred queue backdrop.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = (1f - queueProgress() * 2f).coerceIn(0f, 1f) }) {
            overlay()
        }

        if (playbackError != null && !showLyrics) {
            Box(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
            ) {
                PlaybackError(error = playbackError, retry = onRetry)
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .graphicsLayer { alpha = (1f - queueProgress() * 2f).coerceIn(0f, 1f) }
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title, color = textColor, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        artist, color = textColor.copy(alpha = 0.7f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                val actionButton: @Composable (Int, Boolean, () -> Unit) -> Unit = { res, enabled, click ->
                    when (buttonShape) {
                        PlayerButtonShape.APPLE -> BareButton(res, appleTint(textColor, appleButtonColor), 26.dp, 44.dp, click, enabled = enabled)
                        PlayerButtonShape.PILL -> BareButton(res, textColor, 26.dp, 44.dp, click, enabled = enabled)
                        PlayerButtonShape.ROUND -> FilledSmall(res, buttonColor, iconColor, enabled = enabled, onClick = click)
                    }
                }
                // Like and lyrics stay side by side. Fullscreen is reached by tapping the
                // artwork instead of a dedicated button.
                actionButton(favRes, !isListenTogetherGuest, onFavorite)
                actionButton(
                    R.drawable.lyrics,
                    true,
                    onLyrics,
                )
                when (buttonShape) {
                    PlayerButtonShape.APPLE -> BareButton(R.drawable.more_horiz, appleTint(textColor, appleButtonColor), 26.dp, 44.dp, onMore)
                    PlayerButtonShape.PILL -> BareButton(R.drawable.more_horiz, textColor, 26.dp, 44.dp, onMore)
                    PlayerButtonShape.ROUND -> {
                        Spacer(Modifier.width(8.dp))
                        FilledSmall(R.drawable.more_horiz, buttonColor, iconColor, onClick = onMore)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            seekBar()
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                Text(fmt(position), color = textColor.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.weight(1f))
                Text("-" + fmt(total - position), color = textColor.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
            }

            // Fullscreen lyrics: hide the transport buttons and bottom row, keep title and seek bar.
            AnimatedVisibility(visible = !isFullScreen) {
            Column {
            val canPrev = canSkipPrevious && !isListenTogetherGuest
            val canNext = canSkipNext && !isListenTogetherGuest
            when (buttonShape) {
                PlayerButtonShape.PILL -> {
                    val backSource = remember { MutableInteractionSource() }
                    val playSource = remember { MutableInteractionSource() }
                    val nextSource = remember { MutableInteractionSource() }
                    val backPressed by backSource.collectIsPressedAsState()
                    val playPressed by playSource.collectIsPressedAsState()
                    val nextPressed by nextSource.collectIsPressedAsState()
                    val pillSpring = spring<Float>(dampingRatio = 0.6f, stiffness = 500f)
                    val playWeight by animateFloatAsState(
                        targetValue = if (playPressed) 1.9f else if (backPressed || nextPressed) 1.1f else 1.3f,
                        animationSpec = pillSpring, label = "playPauseWeight",
                    )
                    val backWeight by animateFloatAsState(
                        targetValue = if (backPressed) 0.65f else if (playPressed) 0.35f else 0.45f,
                        animationSpec = pillSpring, label = "backButtonWeight",
                    )
                    val nextWeight by animateFloatAsState(
                        targetValue = if (nextPressed) 0.65f else if (playPressed) 0.35f else 0.45f,
                        animationSpec = pillSpring, label = "nextButtonWeight",
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledIconButton(
                            onClick = onPrevious,
                            enabled = canPrev,
                            shape = RoundedCornerShape(50),
                            interactionSource = backSource,
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = sideButtonColor, contentColor = sideIconColor),
                            modifier = Modifier.height(68.dp).weight(backWeight),
                        ) { Icon(painterResource(R.drawable.nm_skip_previous), null, modifier = Modifier.size(32.dp)) }
                        Spacer(Modifier.width(8.dp))
                        FilledIconButton(
                            onClick = onPlayPause,
                            shape = RoundedCornerShape(50),
                            interactionSource = playSource,
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = buttonColor, contentColor = iconColor),
                            modifier = Modifier.height(68.dp).weight(playWeight),
                        ) {
                            PlayPauseButtonContentWithBuffer(
                                iconRes = playRes,
                                iconSize = 32.dp,
                                iconTint = LocalContentColor.current,
                                isBuffering = isBuffering,
                                indicatorColor = LocalContentColor.current,
                                showIconWhileBuffering = false,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledIconButton(
                            onClick = onNext,
                            enabled = canNext,
                            shape = RoundedCornerShape(50),
                            interactionSource = nextSource,
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = sideButtonColor, contentColor = sideIconColor),
                            modifier = Modifier.height(68.dp).weight(nextWeight).then(if (canNext) Modifier.smoothSkipOnHold() else Modifier),
                        ) { Icon(painterResource(R.drawable.nm_skip_next), null, modifier = Modifier.size(32.dp)) }
                    }
                }

                PlayerButtonShape.ROUND -> Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundFilled(R.drawable.nm_skip_previous, sideButtonColor, sideIconColor, 68.dp, 32.dp, onPrevious, enabled = canPrev)
                    RoundFilled(playRes, buttonColor, iconColor, 88.dp, 40.dp, onPlayPause, isBuffering = isBuffering)
                    RoundFilled(R.drawable.nm_skip_next, sideButtonColor, sideIconColor, 68.dp, 32.dp, onNext, holdToSmoothSkip = true, enabled = canNext)
                }

                PlayerButtonShape.APPLE -> Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BareButton(R.drawable.nm_skip_previous, appleTint(textColor, appleButtonColor), 44.dp, 72.dp, onPrevious, enabled = canPrev)
                    BareButton(playRes, appleTint(textColor, appleButtonColor), 64.dp, 96.dp, onPlayPause, isBuffering = isBuffering)
                    BareButton(R.drawable.nm_skip_next, appleTint(textColor, appleButtonColor), 44.dp, 72.dp, onNext, holdToSmoothSkip = true, enabled = canNext)
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallIcon(
                    R.drawable.bedtime,
                    if (sleepTimerActive) MaterialTheme.colorScheme.primary else textColor,
                    if (sleepTimerActive) 1f else 0.8f,
                    enabled = !isListenTogetherGuest,
                    onClick = onSleepTimer,
                )
                SmallIcon(R.drawable.queue_music, textColor, 0.8f, onClick = onQueue)
            }
            }
            }
        }
    }
}

private fun appleTint(textColor: Color, apple: Color): Color =
    if (apple != Color.Unspecified) apple else textColor
