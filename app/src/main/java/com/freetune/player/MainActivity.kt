package com.freetune.player

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.freetune.player.databinding.ActivityMainBinding
import com.google.android.material.chip.Chip
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class Tab { RADIO, FREE, LOCAL }

    /** A quick-pick genre/category button and the search it runs. */
    private class Pick(val label: String, val load: () -> List<Track>)

    private lateinit var b: ActivityMainBinding
    private val adapter = TrackAdapter { pos -> onItemClicked(pos) }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val controller: MediaController?
        get() = controllerFuture?.takeIf { it.isDone }?.let { runCatching { it.get() }.getOrNull() }

    private var tab = Tab.RADIO
    private var loadJob: Job? = null
    private var loadSeq = 0
    private var lastLoad: (() -> Unit)? = null
    private var localAll: List<Track> = emptyList()

    /** When an Archive album is open, the search results to return to on Back. */
    private var albumParent: Pair<String, List<Track>>? = null

    private val radioPicks = listOf(
        Pick("Top") { RadioSource.top() },
        Pick("Bangladesh") { RadioSource.byCountry("BD") },
        Pick("Bangla") { RadioSource.byTag("bangla") },
        Pick("Hindi") { RadioSource.byTag("hindi") },
        Pick("Bollywood") { RadioSource.byTag("bollywood") },
        Pick("Pop") { RadioSource.byTag("pop") },
        Pick("Rock") { RadioSource.byTag("rock") },
        Pick("Lo-fi") { RadioSource.byTag("lofi") },
        Pick("EDM") { RadioSource.byTag("electronic") },
        Pick("Hip-hop") { RadioSource.byTag("hiphop") },
        Pick("Jazz") { RadioSource.byTag("jazz") },
        Pick("Classical") { RadioSource.byTag("classical") },
        Pick("Islamic") { RadioSource.byTag("islamic") },
        Pick("Chill") { RadioSource.byTag("chillout") },
    )

    private val freePicks = listOf(
        Pick("Popular") { ArchiveSource.search("collection:(etree OR netlabels OR georgeblood)") },
        Pick("Live concerts") { ArchiveSource.search("collection:etree") },
        Pick("Netlabel") { ArchiveSource.search("collection:netlabels") },
        Pick("Old 78s") { ArchiveSource.search("collection:georgeblood") },
        Pick("Electronic") { ArchiveSource.search("subject:electronic") },
        Pick("Rock") { ArchiveSource.search("subject:rock") },
        Pick("Jazz") { ArchiveSource.search("subject:jazz") },
        Pick("Blues") { ArchiveSource.search("subject:blues") },
        Pick("Classical") { ArchiveSource.search("subject:classical") },
        Pick("Ambient") { ArchiveSource.search("subject:ambient") },
        Pick("Bengali 78s") { ArchiveSource.search("bengali OR bangla") },
    )

    private val askAudioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadLocal() else showList(emptyList(), getString(R.string.local_permission_needed))
        }

    private val askNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = updateMiniPlayer()

        override fun onPlayerError(error: PlaybackException) {
            val c = controller ?: return
            Toast.makeText(this@MainActivity, R.string.cant_play, Toast.LENGTH_SHORT).show()
            if (c.hasNextMediaItem()) {
                c.seekToNextMediaItem()
                c.prepare()
                c.play()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter

        b.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_radio -> selectTab(Tab.RADIO)
                R.id.nav_free -> selectTab(Tab.FREE)
                R.id.nav_local -> selectTab(Tab.LOCAL)
            }
            true
        }

        b.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { runSearch(); true } else false
        }
        b.searchButton.setOnClickListener { runSearch() }

        b.empty.setOnClickListener { if (adapter.items.isEmpty()) lastLoad?.invoke() }
        b.header.setOnClickListener { if (albumParent != null) onBackPressedDispatcher.onBackPressed() }
        b.miniPlay.setOnClickListener { togglePlay() }
        b.miniNext.setOnClickListener { controller?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() } }
        b.miniPrev.setOnClickListener { controller?.seekToPrevious() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val parent = albumParent
                if (parent != null) {
                    albumParent = null
                    showList(parent.second, header = parent.first)
                } else {
                    // Go to background instead of closing, so music keeps playing.
                    moveTaskToBack(true)
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        selectTab(Tab.RADIO)
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            controller?.addListener(playerListener)
            updateMiniPlayer()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    // ---------- Tabs & loading ----------

    private fun selectTab(newTab: Tab) {
        tab = newTab
        albumParent = null
        b.searchInput.setText("")
        b.searchInput.setHint(
            when (newTab) {
                Tab.RADIO -> R.string.search_radio
                Tab.FREE -> R.string.search_free
                Tab.LOCAL -> R.string.search_local
            }
        )
        when (newTab) {
            Tab.RADIO -> { buildChips(radioPicks); runPick(radioPicks.first()) }
            Tab.FREE -> { buildChips(freePicks); runPick(freePicks.first()) }
            Tab.LOCAL -> { buildChips(emptyList()); openLocal() }
        }
    }

    private fun buildChips(picks: List<Pick>) {
        b.chips.removeAllViews()
        b.chipScroll.visibility = if (picks.isEmpty()) View.GONE else View.VISIBLE
        picks.forEachIndexed { i, pick ->
            val chip = layoutInflater.inflate(R.layout.item_chip, b.chips, false) as Chip
            chip.id = View.generateViewId()
            chip.text = pick.label
            chip.setOnClickListener {
                albumParent = null
                runPick(pick)
            }
            b.chips.addView(chip)
            if (i == 0) chip.isChecked = true
        }
        b.chipScroll.scrollTo(0, 0)
    }

    private fun runPick(pick: Pick) = load(pick.label) { pick.load() }

    private fun runSearch() {
        val q = b.searchInput.text?.toString()?.trim().orEmpty()
        hideKeyboard()
        if (q.isEmpty()) return
        b.chips.clearCheck()
        albumParent = null
        when (tab) {
            Tab.RADIO -> load("“$q”") { RadioSource.search(q) }
            Tab.FREE -> load("“$q”") { ArchiveSource.search(q) }
            Tab.LOCAL -> {
                val hits = localAll.filter {
                    it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
                }
                showList(hits, header = "“$q”")
            }
        }
    }

    private fun load(header: String, block: () -> List<Track>) {
        lastLoad = { load(header, block) }
        loadJob?.cancel()
        b.progress.visibility = View.VISIBLE
        b.empty.visibility = View.GONE
        val seq = ++loadSeq
        loadJob = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { block() }
                if (seq == loadSeq) showList(result, header = header)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only the newest request may show an error; older ones were replaced.
                if (seq == loadSeq) showList(emptyList(), errorText(e))
            } finally {
                if (seq == loadSeq) b.progress.visibility = View.GONE
            }
        }
    }

    private fun errorText(e: Exception): String {
        val reason = when (e) {
            is java.net.SocketTimeoutException -> "the server took too long"
            is java.net.UnknownHostException -> "no internet connection"
            else -> e.message?.take(60) ?: e.javaClass.simpleName
        }
        return getString(R.string.load_failed) + "\n(" + reason + ")"
    }

    private fun showList(items: List<Track>, emptyMessage: String? = null, header: String? = null) {
        adapter.items = items
        b.list.scrollToPosition(0)
        b.header.text = header.orEmpty()
        b.header.visibility = if (header.isNullOrEmpty()) View.GONE else View.VISIBLE
        if (items.isEmpty()) {
            b.empty.text = emptyMessage ?: getString(R.string.nothing_found)
            b.empty.visibility = View.VISIBLE
        } else {
            b.empty.visibility = View.GONE
        }
    }

    private fun openLocal() {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            loadLocal()
        } else {
            showList(emptyList(), getString(R.string.local_permission_needed))
            askAudioPermission.launch(perm)
        }
    }

    private fun loadLocal() = load(getString(R.string.tab_local)) {
        LocalSource.load(this).also { localAll = it }
    }

    // ---------- Playback ----------

    private fun onItemClicked(position: Int) {
        val items = adapter.items
        val track = items.getOrNull(position) ?: return
        if (track.kind == Kind.ALBUM) {
            openAlbum(track)
        } else {
            playQueue(items, position)
        }
    }

    private fun openAlbum(album: Track) {
        val parentHeader = b.header.text?.toString().orEmpty()
        val parentItems = adapter.items
        loadJob?.cancel()
        b.progress.visibility = View.VISIBLE
        val seq = ++loadSeq
        loadJob = lifecycleScope.launch {
            try {
                val tracks = withContext(Dispatchers.IO) { ArchiveSource.tracks(album.uri) }
                if (seq != loadSeq) return@launch
                albumParent = parentHeader to parentItems
                showList(tracks, getString(R.string.album_empty), header = "◀  ${album.title}")
                if (tracks.isNotEmpty()) playQueue(tracks, 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (seq == loadSeq) Toast.makeText(this@MainActivity, errorText(e), Toast.LENGTH_LONG).show()
            } finally {
                if (seq == loadSeq) b.progress.visibility = View.GONE
            }
        }
    }

    private fun playQueue(tracks: List<Track>, startIndex: Int) {
        val c = controller
        if (c == null) {
            Toast.makeText(this, R.string.player_starting, Toast.LENGTH_SHORT).show()
            return
        }
        val playable = tracks.filter { it.kind != Kind.ALBUM }
        val start = playable.indexOf(tracks[startIndex]).coerceAtLeast(0)
        val startPos = if (playable[start].kind == Kind.RADIO) C.TIME_UNSET else 0L
        c.setMediaItems(playable.map { it.toMediaItem() }, start, startPos)
        c.prepare()
        c.play()
    }

    private fun Track.toMediaItem(): MediaItem {
        val u = Uri.parse(uri)
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(u)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(u).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(subtitle)
                    .setArtworkUri(art?.let(Uri::parse))
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()
    }

    private fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) {
            c.pause()
        } else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition()
            c.play()
        }
    }

    private fun updateMiniPlayer() {
        val c = controller
        val item = c?.currentMediaItem
        if (c == null || item == null) {
            b.miniPlayer.visibility = View.GONE
            adapter.playingId = null
            return
        }
        b.miniPlayer.visibility = View.VISIBLE
        adapter.playingId = item.mediaId

        val md = c.mediaMetadata
        b.miniTitle.text = md.title ?: item.mediaMetadata.title ?: ""
        b.miniSubtitle.text = when {
            c.playbackState == Player.STATE_BUFFERING && c.playWhenReady -> getString(R.string.loading)
            else -> md.artist ?: item.mediaMetadata.artist ?: ""
        }
        val showPause = c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)
        b.miniPlay.setImageResource(if (showPause) R.drawable.ic_pause else R.drawable.ic_play)
        b.miniPlay.contentDescription = getString(if (showPause) R.string.pause else R.string.play)

        val art = item.mediaMetadata.artworkUri
        if (art != null) b.miniArt.load(art) { placeholder(R.drawable.ic_music); error(R.drawable.ic_music) }
        else b.miniArt.load(R.drawable.ic_music)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(b.searchInput.windowToken, 0)
        b.searchInput.clearFocus()
    }
}
