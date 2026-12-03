package com.freetune.player

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class Tab { RADIO, FREE, LIBRARY, LOCAL }

    /** A quick-pick genre/category button and the search it runs. */
    private class Pick(val label: String, val load: () -> List<Track>)

    private lateinit var b: ActivityMainBinding
    private val adapter = TrackAdapter(
        onClick = { pos -> onItemClicked(pos) },
        onFavorite = { pos -> toggleFavoriteAt(pos) },
        onMore = { pos, anchor -> showItemMenu(pos, anchor) },
    )

    /** The Library playlist currently open (or Favourites), if any. */
    private var openPlaylistId: String? = null
    private val ui = Handler(Looper.getMainLooper())

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val controller: MediaController?
        get() = controllerFuture?.takeIf { it.isDone }?.let { runCatching { it.get() }.getOrNull() }

    private var tab = Tab.RADIO
    private var loadJob: Job? = null
    private var loadSeq = 0
    private var lastLoad: (() -> Unit)? = null
    /** What tapping the empty/error message does (retry, or jump to radio). */
    private var emptyAction: (() -> Unit)? = null
    private var localAll: List<Track> = emptyList()

    /** Results already fetched (key -> time, list), so going back to them is instant. */
    private val cache = LinkedHashMap<String, Pair<Long, List<Track>>>()
    private val cacheTtlMs = 15 * 60_000L

    /** What each tab last showed, restored when you switch back to it. */
    private val tabState = HashMap<Tab, Pair<String, List<Track>>>()
    private val currentPick = HashMap<Tab, Pick>()
    private val chipViews = ArrayList<Pair<Pick, Chip>>()

    /** When an Archive album is open, the list to return to on Back. */
    private var albumParent: Pair<String, List<Track>>? = null

    private var suppressWatcher = false
    private val typingSearch = Runnable { runSearch(fromTyping = true) }

    private var miniArtShown: Uri? = null
    private var npArtShown: Uri? = null
    private var userSeeking = false
    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            ui.postDelayed(this, 500)
        }
    }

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
        Pick("Trending") { AudiusSource.trending() },
        Pick("Bangla") { AudiusSource.search("bangla") },
        Pick("Hindi") { AudiusSource.search("hindi") },
        Pick("Lo-fi") { AudiusSource.trending("Lo-Fi") },
        Pick("Pop") { AudiusSource.trending("Pop") },
        Pick("Hip-hop") { AudiusSource.trending("Hip-Hop/Rap") },
        Pick("Electronic") { AudiusSource.trending("Electronic") },
        Pick("Rock") { AudiusSource.trending("Rock") },
        Pick("R&B") { AudiusSource.trending("R&B/Soul") },
        Pick("Acoustic") { AudiusSource.trending("Acoustic") },
        Pick("DJ Mixes") { HearthisSource.popular() },
        Pick("Bangla DJ") { HearthisSource.search("bangla") },
        Pick("Classical") { CommonsSource.search("Mozart OR Bach OR Beethoven OR Chopin", 40) },
        Pick("Live concerts") { ArchiveSource.browse("collection:etree") },
        Pick("Old 78s") { ArchiveSource.browse("collection:georgeblood") },
    )

    private val askAudioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadLocal() else showList(emptyList(), getString(R.string.local_permission_needed))
        }

    private val askNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = updatePlayerViews()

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
        b.list.setHasFixedSize(true)
        b.list.itemAnimator = null
        b.list.adapter = adapter

        b.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_radio -> selectTab(Tab.RADIO)
                R.id.nav_free -> selectTab(Tab.FREE)
                R.id.nav_library -> selectTab(Tab.LIBRARY)
                R.id.nav_local -> selectTab(Tab.LOCAL)
            }
            true
        }
        b.bottomNav.setOnItemReselectedListener { b.list.smoothScrollToPosition(0) }

        setupSearch()
        setupPlayerControls()

        b.empty.setOnClickListener { if (adapter.items.isEmpty()) emptyAction?.invoke() }
        b.header.setOnClickListener { if (albumParent != null || openPlaylistId != null) closeAlbum() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    b.np.root.visibility == View.VISIBLE -> hideNowPlaying()
                    albumParent != null || openPlaylistId != null -> closeAlbum()
                    // Go to background instead of closing, so music keeps playing.
                    else -> moveTaskToBack(true)
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        LibraryStore.init(this)
        selectTab(Tab.FREE)
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            controller?.addListener(playerListener)
            updatePlayerViews()
            if (b.np.root.visibility == View.VISIBLE) startTicker()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        stopTicker()
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    // ---------- Search ----------

    private fun setupSearch() {
        b.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                ui.removeCallbacks(typingSearch)
                runSearch(fromTyping = false)
                true
            } else false
        }
        b.searchButton.setOnClickListener {
            ui.removeCallbacks(typingSearch)
            runSearch(fromTyping = false)
        }
        // Search as you type: wait until typing pauses, then search.
        b.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressWatcher) return
                ui.removeCallbacks(typingSearch)
                val q = s?.toString()?.trim().orEmpty()
                when {
                    tab == Tab.LOCAL -> filterLocal(q)
                    tab == Tab.LIBRARY -> filterLibrary(q)
                    q.isEmpty() -> currentPick[tab]?.let { runPick(it) }
                    q.length >= 2 -> ui.postDelayed(typingSearch, 650)
                }
            }
        })
    }

    private fun runSearch(fromTyping: Boolean) {
        val q = b.searchInput.text?.toString()?.trim().orEmpty()
        if (!fromTyping) hideKeyboard()
        if (q.isEmpty()) return
        albumParent = null
        when (tab) {
            Tab.RADIO -> {
                checkChip(null)
                load("radio:q:${q.lowercase()}", "“$q”") { RadioSource.search(q) }
            }
            Tab.FREE -> {
                checkChip(null)
                searchSongs(q)
            }
            Tab.LIBRARY -> filterLibrary(q)
            Tab.LOCAL -> filterLocal(q)
        }
    }

    /**
     * Searches all free song sources at once and shows results as each one answers,
     * so one slow source never holds up the rest. Each source gets at most 10 seconds.
     */
    private fun searchSongs(q: String) {
        val key = "free:q:${q.lowercase()}"
        val header = "“$q”"
        val retry = { cache.remove(key); searchSongs(q) }
        lastLoad = retry
        emptyAction = retry
        loadJob?.cancel()
        val seq = ++loadSeq

        val hit = cache[key]
        if (hit != null && System.currentTimeMillis() - hit.first < cacheTtlMs) {
            b.progress.visibility = View.GONE
            showList(hit.second, header = header)
            return
        }

        adapter.items = emptyList()
        b.empty.visibility = View.GONE
        b.progress.visibility = View.VISIBLE
        b.header.text = getString(R.string.searching, q)
        b.header.visibility = View.VISIBLE

        // Order matters for mixing: Audius, hearthis, Wikimedia, Jamendo, then Archive albums.
        val sources: List<() -> List<Track>> = listOf(
            { AudiusSource.search(q) },
            { HearthisSource.search(q) },
            { CommonsSource.search(q, 15) },
            { JamendoSource.search(q) },
            { ArchiveSource.search(q) },
        )
        val futures = sources.map { src -> searchPool.submit(java.util.concurrent.Callable { src() }) }
        val results = arrayOfNulls<List<Track>>(sources.size)
        var failures = 0
        var lastError: Exception? = null
        val deadline = System.currentTimeMillis() + 10_000

        var onlyRemixes = false
        fun merged(): List<Track> {
            val r = rankSongs(q, mergeResults(results[0].orEmpty(), results[1].orEmpty(), results[2].orEmpty(), results[3].orEmpty()))
            onlyRemixes = r.onlyRemixes
            // Archive albums: keep only ones whose title matches too.
            val albums = rankSongs(q, results[4].orEmpty()).songs.take(15)
            return r.songs + albums
        }

        loadJob = lifecycleScope.launch {
            var shownAny = false
            futures.mapIndexed { i, f ->
                launch {
                    // Wait for this source (off the main thread), up to the shared deadline.
                    val (r, err) = withContext(Dispatchers.IO) {
                        try {
                            f.get((deadline - System.currentTimeMillis()).coerceAtLeast(1),
                                java.util.concurrent.TimeUnit.MILLISECONDS) to null
                        } catch (e: java.util.concurrent.TimeoutException) {
                            f.cancel(true)
                            null to java.net.SocketTimeoutException()
                        } catch (e: java.util.concurrent.ExecutionException) {
                            null to ((e.cause as? Exception) ?: e)
                        }
                    }
                    if (err != null) {
                        failures++
                        lastError = err
                    }
                    results[i] = r.orEmpty()
                    if (seq != loadSeq) return@launch
                    val m = merged()
                    if (m.isNotEmpty()) {
                        b.progress.visibility = View.GONE
                        b.empty.visibility = View.GONE
                        adapter.items = m
                        if (!shownAny) {
                            b.list.scrollToPosition(0)
                            shownAny = true
                        }
                    }
                }
            }.forEach { it.join() }

            if (seq != loadSeq) return@launch
            b.progress.visibility = View.GONE
            val m = merged()
            if (m.isEmpty()) {
                val err = lastError
                if (failures == sources.size && err != null) showList(emptyList(), errorText(err))
                else showList(emptyList(), getString(R.string.free_not_found, q))
            } else {
                putCache(key, m)
                val h = if (onlyRemixes) getString(R.string.only_remixes, q) else header
                tabState[tab] = h to m
                b.header.text = h
            }
        }
    }

    /** Words that mark remixes, DJ edits and re-uploads rather than the original song. */
    private val remixWords = listOf(
        "remix", "rmx", "dj", "mix", "mixtape", "mashup", "edit", "bootleg", "slowed", "reverb",
        "sped up", "speed up", "nightcore", "8d", "bass boost", "bass boosted", "jhankar", "jhankar beats",
        "cover", "karaoke", "ringtone", "status", "lofi", "lo-fi", "trap", "flip",
    )

    /** Result of filtering and ordering search results. */
    private class Ranked(val songs: List<Track>, val onlyRemixes: Boolean)

    /** Splits text into lowercase words (letters/digits in any script). */
    private fun tokens(text: String): List<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    /**
     * Makes different spellings of the same Hindi/Bangla word match:
     * "naa"/"nah"/"na", "kehna"/"kahna" stay close, "kabhi"/"kabi", "w"/"v", "ee"/"i", "oo"/"u".
     */
    private fun norm(word: String): String {
        var x = word.lowercase()
            .replace("ee", "i").replace("oo", "u").replace("ph", "f").replace('w', 'v')
            .replace("h", "")
        val sb = StringBuilder()
        for (c in x) if (sb.isEmpty() || sb.last() != c) sb.append(c) // "naa" -> "na"
        x = sb.toString()
        return x.ifEmpty { word.lowercase() }
    }

    /** True if a search word matches one of the title's words (same word, or a prefix of it). */
    private fun wordMatches(q: String, titleWords: List<String>): Boolean = titleWords.any { t ->
        t == q || (q.length >= 3 && t.startsWith(q)) || (t.length >= 3 && q.startsWith(t) && q.length - t.length <= 1) ||
            // one-letter vowel difference, e.g. "kehna"/"kahna"
            (q.length >= 4 && q.length == t.length && q.zip(t).count { (a, b) -> a != b } == 1 &&
                q.zip(t).first { (a, b) -> a != b }.let { (a, b) -> a in "aeiou" && b in "aeiou" })
    }

    /** Words that mark remixes, DJ edits and re-uploads rather than the original song. */
    private val remixWords = listOf(
        "remix", "rmx", "dj", "mix", "mixtape", "mashup", "edit", "bootleg", "slowed", "reverb",
        "sped up", "speed up", "nightcore", "8d", "bass boost", "bass boosted", "jhankar", "jhankar beats",
        "cover", "karaoke", "ringtone", "status", "lofi", "lo-fi", "trap", "flip", "vdj",
    )

    /**
     * Keeps only songs whose title/artist match most of the search words (spelling-tolerant),
     * then orders them so the original comes first and remixes, DJ edits and long mixes last,
     * unless the search itself asks for them (e.g. "bangla dj remix").
     */
    /** Style/language words: searching only these means "songs of this kind", not a title. */
    private val styleWords = setOf(
        "bangla", "bengali", "hindi", "english", "urdu", "punjabi", "tamil", "telugu", "arabic", "nepali",
        "lofi", "lo", "fi", "rock", "pop", "jazz", "blues", "edm", "electronic", "hiphop", "hip", "hop", "rap",
        "classical", "romantic", "sad", "love", "chill", "party", "dance", "acoustic", "instrumental", "folk",
        "sufi", "qawwali", "islamic", "nasheed", "devotional", "bollywood", "kpop", "metal", "reggae", "trance",
        "house", "techno", "ambient", "piano", "guitar", "relax", "relaxing", "sleep", "study", "workout", "old",
    )

    private fun rankSongs(query: String, songs: List<Track>): Ranked {
        val qLower = query.lowercase()
        val rawWords = keywords(query)
        val qWords = rawWords.map { norm(it) }.distinct()
        val n = qWords.size
        // Only style words (e.g. "bangla", "sad hindi") -> show everything, just ordered.
        val styleOnly = rawWords.all { it in styleWords }
        val need = when {
            styleOnly -> 0
            n <= 2 -> n
            else -> kotlin.math.ceil(n * 0.75).toInt()
        }
        val unwanted = remixWords.filter { w -> !qLower.contains(w) }
        val unwantedRx = if (unwanted.isEmpty()) null else Regex(
            "(^|[^\\p{L}\\p{N}])(" + unwanted.joinToString("|") { Regex.escape(it) } + ")($|[^\\p{L}\\p{N}])"
        )
        val wantsLong = listOf("mix", "set", "live", "concert", "podcast").any { qLower.contains(it) }

        class Scored(val t: Track, val score: Int, val remix: Boolean, val index: Int)

        val kept = ArrayList<Scored>()
        songs.forEachIndexed { i, t ->
            val title = t.title.lowercase()
            val artist = t.subtitle.substringBefore(" · ").lowercase()
            val titleWords = tokens(title).map { norm(it) }
            val allWords = titleWords + tokens(artist).map { norm(it) }
            val matched = qWords.count { wordMatches(it, allWords) }
            if (matched < need) return@forEachIndexed // not what was searched for
            val inTitle = qWords.count { wordMatches(it, titleWords) }

            var sc = matched * 10 + inTitle * 4
            if (title.contains("official") || title.contains("original")) sc += 6
            val remix = unwantedRx?.containsMatchIn(title) == true ||
                (unwanted.contains("dj") && (artist.startsWith("dj ") || artist.startsWith("dj.")))
            if (remix) sc -= 30
            if (!wantsLong && t.durationSec > 600) sc -= 25
            sc += when {
                t.subtitle.endsWith("Audius") -> 3
                t.subtitle.endsWith("Jamendo") -> 2
                else -> 0
            }
            kept += Scored(t, sc, remix, i)
        }
        val ordered = kept.sortedWith(compareByDescending<Scored> { it.score }.thenBy { it.index })
        return Ranked(ordered.map { it.t }, ordered.isNotEmpty() && ordered.all { it.remix })
    }

    /**
     * Mixes songs from several sources: mostly the first (best search), with the others
     * woven in so every source shows up near the top. Removes duplicates by title+artist.
     */
    private fun mergeResults(vararg lists: List<Track>): List<Track> {
        val out = ArrayList<Track>()
        val seen = HashSet<String>()
        val queues = lists.map { ArrayDeque(it) }
        // Per 9 songs: 4 Audius, 2 hearthis, 2 Jamendo, 1 Wikimedia.
        val pattern = intArrayOf(0, 0, 1, 3, 0, 0, 1, 3, 2)
        var i = 0
        while (queues.any { it.isNotEmpty() }) {
            val want = pattern[i++ % pattern.size].coerceAtMost(queues.size - 1)
            val q = queues[want].takeIf { it.isNotEmpty() } ?: queues.first { it.isNotEmpty() }
            val t = q.removeFirst()
            if (seen.add(t.title.lowercase().trim() + "|" + t.subtitle.substringBefore(" · ").lowercase()))
                out += t
        }
        return out
    }

    private fun filterLocal(q: String) {
        if (q.isEmpty()) {
            showList(localAll, header = getString(R.string.tab_local))
            return
        }
        val ws = words(q)
        val hits = localAll.filter { t ->
            val text = (t.title + " " + t.subtitle).lowercase()
            ws.all { text.contains(it) }
        }
        showList(hits, header = "“$q”")
    }

    // ---------- Tabs & loading ----------

    private fun selectTab(newTab: Tab) {
        tab = newTab
        albumParent = null
        openPlaylistId = null
        ui.removeCallbacks(typingSearch)
        suppressWatcher = true
        b.searchInput.setText("")
        suppressWatcher = false
        b.searchInput.setHint(
            when (newTab) {
                Tab.RADIO -> R.string.search_radio
                Tab.FREE -> R.string.search_free
                Tab.LIBRARY -> R.string.search_library
                Tab.LOCAL -> R.string.search_local
            }
        )
        val picks = when (newTab) {
            Tab.RADIO -> radioPicks
            Tab.FREE -> freePicks
            Tab.LIBRARY, Tab.LOCAL -> emptyList()
        }
        buildChips(picks)

        // Switching back to a tab shows what it had before, instantly.
        val saved = tabState[newTab]
        when {
            newTab == Tab.LOCAL -> openLocal()
            newTab == Tab.LIBRARY -> showLibrary()
            saved != null -> {
                loadJob?.cancel()
                ++loadSeq
                b.progress.visibility = View.GONE
                checkChip(currentPick[newTab])
                showList(saved.second, header = saved.first)
            }
            else -> runPick(currentPick[newTab] ?: picks.first())
        }
    }

    private fun buildChips(picks: List<Pick>) {
        b.chips.removeAllViews()
        chipViews.clear()
        b.chipScroll.visibility = if (picks.isEmpty()) View.GONE else View.VISIBLE
        picks.forEach { pick ->
            val chip = layoutInflater.inflate(R.layout.item_chip, b.chips, false) as Chip
            chip.id = View.generateViewId()
            chip.text = pick.label
            chip.setOnClickListener {
                albumParent = null
                ui.removeCallbacks(typingSearch)
                if (!b.searchInput.text.isNullOrEmpty()) {
                    suppressWatcher = true
                    b.searchInput.setText("")
                    suppressWatcher = false
                }
                hideKeyboard()
                runPick(pick)
            }
            b.chips.addView(chip)
            chipViews += pick to chip
        }
        b.chipScroll.scrollTo(0, 0)
    }

    private fun checkChip(pick: Pick?) {
        if (pick == null) {
            b.chips.clearCheck()
            return
        }
        chipViews.firstOrNull { it.first === pick }?.second?.isChecked = true
    }

    private fun runPick(pick: Pick) {
        currentPick[tab] = pick
        checkChip(pick)
        load("${tab.name}:pick:${pick.label}", pick.label) { pick.load() }
    }

    private fun load(
        key: String,
        header: String,
        force: Boolean = false,
        noResults: String? = null,
        onEmptyTap: (() -> Unit)? = null,
        headerFor: ((List<Track>) -> String)? = null,
        block: () -> List<Track>,
    ) {
        val retry = { load(key, header, true, noResults, onEmptyTap, headerFor, block) }
        lastLoad = retry
        emptyAction = onEmptyTap ?: retry
        loadJob?.cancel()
        val seq = ++loadSeq
        val headerOf = { list: List<Track> -> headerFor?.invoke(list) ?: header }

        val hit = cache[key]
        if (!force && hit != null && System.currentTimeMillis() - hit.first < cacheTtlMs) {
            b.progress.visibility = View.GONE
            showList(hit.second, header = headerOf(hit.second))
            return
        }

        b.progress.visibility = View.VISIBLE
        b.empty.visibility = View.GONE
        loadJob = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { block() }
                if (result.isNotEmpty()) putCache(key, result)
                if (seq == loadSeq) showList(result, noResults, header = headerOf(result))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only the newest request may show an error; older ones were replaced.
                if (seq == loadSeq) {
                    emptyAction = retry
                    showList(emptyList(), errorText(e))
                }
            } finally {
                if (seq == loadSeq) b.progress.visibility = View.GONE
            }
        }
    }

    private fun putCache(key: String, list: List<Track>) {
        cache.remove(key)
        cache[key] = System.currentTimeMillis() to list
        while (cache.size > 40) cache.remove(cache.keys.first())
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
            if (albumParent == null && tab != Tab.LOCAL && tab != Tab.LIBRARY) tabState[tab] = header.orEmpty() to items
        }
    }

    private fun openLocal() {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            loadLocal()
        } else {
            emptyAction = { askAudioPermission.launch(perm) }
            showList(emptyList(), getString(R.string.local_permission_needed))
            askAudioPermission.launch(perm)
        }
    }

    private fun loadLocal() {
        if (localAll.isNotEmpty()) showList(localAll, header = getString(R.string.tab_local))
        // Always refresh in case new songs were added.
        load("local:all", getString(R.string.tab_local), force = true) {
            LocalSource.load(this).also { localAll = it }
        }
    }

    // ---------- Library: favourites & playlists ----------

    private fun showLibrary() {
        loadJob?.cancel()
        ++loadSeq
        b.progress.visibility = View.GONE
        emptyAction = null
        openPlaylistId = null
        val entries = ArrayList<Track>()
        entries += Track(
            "lib:new", getString(R.string.new_playlist), "Create your own playlist",
            TrackAdapter.NEW_PLAYLIST, null, Kind.PLAYLIST,
        )
        entries += Track(
            "lib:fav", getString(R.string.favourites), countText(LibraryStore.favorites.size),
            LibraryStore.FAVORITES, null, Kind.PLAYLIST,
        )
        LibraryStore.playlists.forEach { p ->
            entries += Track(
                "lib:pl:${p.id}", p.name, countText(p.tracks.size), p.id,
                p.tracks.firstOrNull { it.art != null }?.art, Kind.PLAYLIST,
            )
        }
        showList(entries, header = getString(R.string.tab_library))
    }

    private fun countText(n: Int) = if (n == 1) "1 song" else "$n songs"

    private fun openPlaylist(id: String) {
        openPlaylistId = id
        emptyAction = null
        showList(
            LibraryStore.tracksOf(id), getString(R.string.playlist_empty),
            header = "◀  ${LibraryStore.nameOf(id)}",
        )
    }

    /** Re-draws the current Library view after a change, keeping the scroll position. */
    private fun refreshLibraryView() {
        if (tab != Tab.LIBRARY || !b.searchInput.text.isNullOrEmpty()) {
            adapter.notifyDataSetChanged()
            return
        }
        val id = openPlaylistId
        if (id == null) {
            showLibrary()
            return
        }
        val tracks = LibraryStore.tracksOf(id)
        adapter.items = tracks
        b.empty.text = getString(R.string.playlist_empty)
        b.empty.visibility = if (tracks.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun filterLibrary(q: String) {
        if (q.isEmpty()) {
            val id = openPlaylistId
            if (id != null) openPlaylist(id) else showLibrary()
            return
        }
        openPlaylistId = null
        val ws = words(q)
        val hits = LibraryStore.allTracks().filter { t ->
            val text = (t.title + " " + t.subtitle).lowercase()
            ws.all { text.contains(it) }
        }
        showList(hits, getString(R.string.library_empty_search), header = "“$q”")
    }

    private fun toggleFavoriteAt(position: Int) {
        val t = adapter.items.getOrNull(position) ?: return
        toggleFavorite(t)
    }

    private fun toggleFavorite(t: Track) {
        val nowFav = LibraryStore.toggleFavorite(t)
        Toast.makeText(
            this, if (nowFav) "Added to Favourites" else "Removed from Favourites", Toast.LENGTH_SHORT
        ).show()
        refreshLibraryView()
        updatePlayerViews()
    }

    private fun showItemMenu(position: Int, anchor: View) {
        val t = adapter.items.getOrNull(position) ?: return
        if (t.kind == Kind.PLAYLIST) {
            showPlaylistMenu(t, anchor)
            return
        }
        val inPlaylist = openPlaylistId
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "Play next")
        menu.menu.add(0, 2, 1, "Add to queue")
        menu.menu.add(0, 3, 2, "Add to playlist…")
        menu.menu.add(0, 4, 3, if (LibraryStore.isFavorite(t.id)) "Remove from Favourites" else "Add to Favourites")
        if (inPlaylist != null) {
            menu.menu.add(0, 5, 4, "Remove from “${LibraryStore.nameOf(inPlaylist)}”")
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> playNext(t)
                2 -> addToQueue(t)
                3 -> pickPlaylistFor(t)
                4 -> toggleFavorite(t)
                5 -> inPlaylist?.let {
                    LibraryStore.removeFromPlaylist(it, t.id)
                    refreshLibraryView()
                }
            }
            true
        }
        menu.show()
    }

    private fun showPlaylistMenu(entry: Track, anchor: View) {
        val id = entry.uri
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "Play all")
        menu.menu.add(0, 2, 1, "Rename")
        menu.menu.add(0, 3, 2, "Delete")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> LibraryStore.tracksOf(id).let { if (it.isNotEmpty()) playQueue(it, 0) }
                2 -> askName("Rename playlist", "Rename", LibraryStore.nameOf(id)) { name ->
                    LibraryStore.renamePlaylist(id, name)
                    refreshLibraryView()
                }
                3 -> MaterialAlertDialogBuilder(this)
                    .setTitle("Delete “${LibraryStore.nameOf(id)}”?")
                    .setMessage("The playlist is removed. The songs themselves are not affected.")
                    .setPositiveButton("Delete") { _, _ ->
                        LibraryStore.deletePlaylist(id)
                        refreshLibraryView()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            true
        }
        menu.show()
    }

    private fun pickPlaylistFor(t: Track) {
        val lists = LibraryStore.playlists.toList()
        val names = arrayOf("＋  New playlist") + lists.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Add to playlist")
            .setItems(names) { _, which ->
                if (which == 0) {
                    askNewPlaylist { p -> addTo(p, t) }
                } else {
                    addTo(lists[which - 1], t)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addTo(p: Playlist, t: Track) {
        val added = LibraryStore.addToPlaylist(p.id, t)
        Toast.makeText(
            this, if (added) "Added to “${p.name}”" else "Already in “${p.name}”", Toast.LENGTH_SHORT
        ).show()
        refreshLibraryView()
    }

    private fun askNewPlaylist(onCreated: (Playlist) -> Unit) {
        askName(getString(R.string.new_playlist), "Create", "") { name ->
            val p = LibraryStore.createPlaylist(name)
            onCreated(p)
        }
    }

    private fun askName(title: String, action: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            hint = "Playlist name"
            setSingleLine(true)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(action) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) onOk(name)
            }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    private fun playNext(t: Track) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            playQueue(listOf(t), 0)
            return
        }
        c.addMediaItem((c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount), t.toMediaItem())
        Toast.makeText(this, "Plays next", Toast.LENGTH_SHORT).show()
    }

    private fun addToQueue(t: Track) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            playQueue(listOf(t), 0)
            return
        }
        c.addMediaItem(t.toMediaItem())
        Toast.makeText(this, "Added to queue", Toast.LENGTH_SHORT).show()
    }

    /** The song playing now, as a Track (for favourites and playlists). */
    private fun currentTrack(): Track? {
        val item = controller?.currentMediaItem ?: return null
        val uri = item.requestMetadata.mediaUri?.toString()
            ?: item.localConfiguration?.uri?.toString() ?: return null
        val md = item.mediaMetadata
        return Track(
            id = item.mediaId,
            title = md.title?.toString().orEmpty(),
            subtitle = md.artist?.toString().orEmpty(),
            uri = uri,
            art = md.artworkUri?.toString(),
            kind = if (item.mediaId.startsWith("radio:")) Kind.RADIO else Kind.SONG,
        )
    }

    // ---------- Albums ----------

    private fun onItemClicked(position: Int) {
        val items = adapter.items
        val track = items.getOrNull(position) ?: return
        when (track.kind) {
            Kind.ALBUM -> openAlbum(track)
            Kind.PLAYLIST ->
                if (track.uri == TrackAdapter.NEW_PLAYLIST) askNewPlaylist { showLibrary() }
                else openPlaylist(track.uri)
            else -> playQueue(items, position)
        }
    }

    private fun openAlbum(album: Track) {
        val parentHeader = b.header.text?.toString().orEmpty()
        val parentItems = adapter.items
        loadJob?.cancel()
        val seq = ++loadSeq
        b.progress.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            try {
                val key = "album:${album.uri}"
                val tracks = cache[key]?.second
                    ?: withContext(Dispatchers.IO) { ArchiveSource.tracks(album.uri) }
                if (tracks.isNotEmpty()) putCache(key, tracks)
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

    private fun closeAlbum() {
        if (openPlaylistId != null) {
            openPlaylistId = null
            showLibrary()
            return
        }
        val parent = albumParent ?: return
        albumParent = null
        showList(parent.second, header = parent.first)
    }

    // ---------- Playback ----------

    private fun playQueue(tracks: List<Track>, startIndex: Int) {
        val c = controller
        if (c == null) {
            Toast.makeText(this, R.string.player_starting, Toast.LENGTH_SHORT).show()
            return
        }
        // Queue only items of the same kind as the one tapped (songs with songs, stations with stations).
        val kind = tracks[startIndex].kind
        val playable = tracks.filter { it.kind == kind }
        if (playable.isEmpty()) return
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

    private fun setupPlayerControls() {
        b.miniPlayer.setOnClickListener { showNowPlaying() }
        b.miniPlay.setOnClickListener { togglePlay() }
        b.miniNext.setOnClickListener { skipNext() }
        b.miniPrev.setOnClickListener { controller?.seekToPrevious() }

        val np = b.np
        np.npClose.setOnClickListener { hideNowPlaying() }
        np.npFav.setOnClickListener { currentTrack()?.let { toggleFavorite(it) } }
        np.npAddTo.setOnClickListener { currentTrack()?.let { pickPlaylistFor(it) } }
        np.npPlay.setOnClickListener { togglePlay() }
        np.npNext.setOnClickListener { skipNext() }
        np.npPrev.setOnClickListener { controller?.seekToPrevious() }
        np.npShuffle.setOnClickListener {
            controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled }
        }
        np.npRepeat.setOnClickListener {
            controller?.let {
                it.repeatMode = when (it.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
        np.npSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) np.npPos.text = formatTime(progress * 1000L)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                controller?.seekTo(sb.progress * 1000L)
            }
        })
    }

    private fun skipNext() {
        controller?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() }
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

    private fun showNowPlaying() {
        if (controller?.currentMediaItem == null) return
        val v = b.np.root
        if (v.visibility == View.VISIBLE) return
        v.animate().cancel()
        v.visibility = View.VISIBLE
        v.alpha = 0f
        v.translationY = b.root.height * 0.25f
        v.animate().alpha(1f).translationY(0f).setDuration(220).start()
        b.np.npTitle.isSelected = true // lets a long title scroll
        npArtShown = null
        updatePlayerViews()
        startTicker()
    }

    private fun hideNowPlaying() {
        val v = b.np.root
        if (v.visibility != View.VISIBLE) return
        stopTicker()
        v.animate().cancel()
        v.animate().alpha(0f).translationY(b.root.height * 0.25f).setDuration(180)
            .withEndAction { v.visibility = View.GONE }.start()
    }

    private fun startTicker() {
        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    private fun stopTicker() = ui.removeCallbacks(ticker)

    private fun isLive(c: Player): Boolean =
        c.isCurrentMediaItemLive || c.currentMediaItem?.mediaId?.startsWith("radio:") == true

    /** Refreshes the mini player and, if open, the Now Playing screen. */
    private fun updatePlayerViews() {
        val c = controller
        val item = c?.currentMediaItem
        if (c == null || item == null) {
            b.miniPlayer.visibility = View.GONE
            adapter.playingId = null
            if (b.np.root.visibility == View.VISIBLE) hideNowPlaying()
            return
        }
        b.miniPlayer.visibility = View.VISIBLE
        adapter.playingId = item.mediaId

        val md = c.mediaMetadata
        val title: CharSequence = md.title ?: item.mediaMetadata.title ?: ""
        val artist: CharSequence = md.artist ?: item.mediaMetadata.artist ?: ""
        val buffering = c.playbackState == Player.STATE_BUFFERING && c.playWhenReady
        val showPause = c.isPlaying || buffering
        val playIcon = if (showPause) R.drawable.ic_pause else R.drawable.ic_play
        val playLabel = getString(if (showPause) R.string.pause else R.string.play)

        b.miniTitle.text = title
        b.miniSubtitle.text = if (buffering) getString(R.string.loading) else artist
        b.miniPlay.setImageResource(playIcon)
        b.miniPlay.contentDescription = playLabel

        val art = item.mediaMetadata.artworkUri
        if (art == null || art != miniArtShown) {
            miniArtShown = art
            if (art != null) b.miniArt.load(art) { placeholder(R.drawable.ic_music); error(R.drawable.ic_music) }
            else b.miniArt.load(R.drawable.ic_music)
        }

        if (b.np.root.visibility != View.VISIBLE) return
        val np = b.np
        if (np.npTitle.text?.toString() != title.toString()) np.npTitle.text = title
        np.npArtist.text = if (buffering) getString(R.string.loading) else artist
        np.npPlay.setImageResource(playIcon)
        np.npPlay.contentDescription = playLabel

        if (art == null || art != npArtShown) {
            npArtShown = art
            if (art != null) {
                np.npArt.load(art) { crossfade(true); placeholder(R.drawable.ic_music); error(R.drawable.ic_music) }
            } else {
                np.npArt.load(R.drawable.ic_music)
            }
        }

        val on = ContextCompat.getColor(this, R.color.brand)
        val off = ContextCompat.getColor(this, R.color.text_secondary)
        ImageViewCompat.setImageTintList(np.npShuffle, ColorStateList.valueOf(if (c.shuffleModeEnabled) on else off))
        np.npRepeat.setImageResource(
            if (c.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
        ImageViewCompat.setImageTintList(np.npRepeat, ColorStateList.valueOf(if (c.repeatMode == Player.REPEAT_MODE_OFF) off else on))
        np.npNext.alpha = if (c.hasNextMediaItem()) 1f else 0.35f
        val fav = LibraryStore.isFavorite(item.mediaId)
        np.npFav.setImageResource(if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline)
        ImageViewCompat.setImageTintList(np.npFav, ColorStateList.valueOf(if (fav) on else ContextCompat.getColor(this, R.color.text_primary)))
        updateProgress()
    }

    private fun updateProgress() {
        val c = controller ?: return
        if (b.np.root.visibility != View.VISIBLE) return
        val np = b.np
        if (isLive(c)) {
            np.npSeek.isEnabled = false
            np.npSeek.max = 1
            np.npSeek.progress = 1
            np.npPos.text = "● " + getString(R.string.live)
            np.npDur.text = ""
            return
        }
        val dur = c.duration
        val known = dur != C.TIME_UNSET && dur > 0
        np.npSeek.isEnabled = known
        if (known) {
            np.npSeek.max = (dur / 1000).toInt().coerceAtLeast(1)
            np.npDur.text = formatTime(dur)
        } else {
            np.npDur.text = "--:--"
        }
        if (!userSeeking) {
            np.npSeek.progress = (c.currentPosition / 1000).toInt()
            np.npPos.text = formatTime(c.currentPosition)
        }
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(b.searchInput.windowToken, 0)
        b.searchInput.clearFocus()
    }
}
