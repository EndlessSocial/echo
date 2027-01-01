package social.endless.echo.mobile

import androidx.annotation.OptIn
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage

@Composable
internal fun PostMedia(entry: FeedEntry, openWeb: () -> Unit) {
    var imageIndex by rememberSaveable(entry.key) { mutableIntStateOf(0) }
    var videoRequested by remember(entry.key) { mutableStateOf(false) }
    val automaticMedia = LocalAutomaticMedia.current
    var loadImages by rememberSaveable(entry.key) { mutableStateOf(false) }
    val images = entry.imageCids
    val currentImage = images.getOrNull(imageIndex) ?: images.firstOrNull()

    if (currentImage != null && !videoRequested && !automaticMedia && !loadImages) {
        EchoOutlinedButton(onClick = { loadImages = true }) { Text("Load images") }
    } else if (currentImage != null && !videoRequested) {
        var attempt by remember(currentImage) { mutableIntStateOf(0) }
        var failed by remember(currentImage) { mutableStateOf(false) }
        if (failed) {
            Text("This image couldn’t load.")
            TextButton(onClick = { failed = false; attempt++ }) { Text("Retry image") }
            TextButton(onClick = openWeb) { Text("Open media on Echo") }
        } else {
            key(attempt) { AsyncImage(
                model = imageModel(currentImage),
                contentDescription = "Post image ${imageIndex + 1} of ${images.size}",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 420.dp),
                onError = { failed = true },
            ) }
        }
        if (images.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = { imageIndex-- }, enabled = imageIndex > 0) { Text("Previous image") }
                TextButton(onClick = { imageIndex++ }, enabled = imageIndex < images.lastIndex) { Text("Next image") }
            }
        }
    }
    entry.videoCid?.let { cid ->
        if (videoRequested) {
            EchoVideo(cid, openWeb)
            TextButton(onClick = { videoRequested = false }) { Text("Close video") }
        } else {
            PostMediaPreview(entry, playLabel = "Play video") { videoRequested = true }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun EchoVideo(cid: String, openWeb: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember(cid) { mutableStateOf<ExoPlayer?>(null) }
    var failed by remember(cid) { mutableStateOf(false) }
    DisposableEffect(cid, lifecycle) {
        val instance = ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus= */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        instance.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = true
            }
        })
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) instance.pause()
        }
        lifecycle.addObserver(observer)
        instance.setMediaItem(MediaItem.fromUri(mediaUrl(cid)))
        instance.prepare()
        instance.playWhenReady = true
        player = instance
        onDispose {
            lifecycle.removeObserver(observer)
            instance.release()
            player = null
        }
    }
    if (failed) {
        Text("This video couldn’t play.")
        TextButton(onClick = openWeb) { Text("Open media on Echo") }
    } else if (player != null) {
        AndroidView(
            factory = {
                PlayerView(it).apply {
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    keepScreenOn = true
                }
            },
            update = { it.player = player },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9),
        )
    }
}


@Composable
internal fun PostMediaPreview(entry: FeedEntry, playLabel: String = "Open video post", onOpen: () -> Unit) {
    val video = entry.videoCid != null
    val poster = if (video) entry.videoPosterCid else entry.imageCids.firstOrNull()
    val automaticMedia = LocalAutomaticMedia.current
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val shape = RoundedCornerShape(10.dp)
    if (!video && poster == null) return
    Box(
        Modifier.fillMaxWidth().aspectRatio(if (video) 16f / 9 else 4f / 3)
            .clip(shape)
            .background(colors.surfaceVariant)
            .border(1.dp, colors.onSurfaceVariant.copy(alpha = .2f), shape)
            .clickable(onClickLabel = if (video) playLabel else "Open photo post", onClick = onOpen),
    ) {
        val loadPoster = poster != null && automaticMedia
        var failed by remember(poster) { mutableStateOf(false) }
        if (loadPoster && !failed) {
            AsyncImage(
                model = imageModel(poster),
                contentDescription = if (video) null else "Post photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                onError = { failed = true },
            )
        }
        if (video || !loadPoster || failed) {
            Box(
                Modifier.align(Alignment.Center).size(47.dp).background(Color.Black.copy(alpha = .70f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (video) Text("\u25B6", color = Color.White, style = MaterialTheme.typography.titleLarge)
                else EchoLineIcon("M3 4h18v16H3z M3 17l6-6 5 5 3-3 4 4", Color.White, 22.dp)
            }
        }

        val source = if (video && entry.videoSize > 0) {
            android.text.format.Formatter.formatShortFileSize(context, entry.videoSize) + " \u00B7 IPFS"
        } else if (video) "IPFS video" else null
        if (source != null) MediaBadge(source, Modifier.align(Alignment.TopStart))
        if (video && entry.videoDuration > 0) {
            val minutes = entry.videoDuration / 60
            val seconds = (entry.videoDuration % 60).toString().padStart(2, '0')
            MediaBadge("$minutes:$seconds", Modifier.align(Alignment.BottomEnd))
        } else if (!video && entry.imageCids.size > 1) {
            MediaBadge("1 / ${entry.imageCids.size}", Modifier.align(Alignment.BottomEnd))
        }
    }
}

@Composable
private fun MediaBadge(label: String, modifier: Modifier) {
    Text(
        label,
        modifier.padding(8.dp)
            .background(Color.Black.copy(alpha = .76f), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 3.dp),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
    )
}
