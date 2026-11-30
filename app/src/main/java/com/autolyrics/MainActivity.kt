package com.autolyrics

import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.autolyrics.media.AppFilter
import com.autolyrics.media.CarDelayLearner
import com.autolyrics.media.MediaListenerService
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.AlbumColors
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import com.autolyrics.util.BackupManager
import com.autolyrics.lyrics.LyricsSource
import android.widget.CheckBox
import com.autolyrics.util.UpdateChecker
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    // ---- Back up / restore settings (file pickers) ----
    private val backupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            uri ?: return@registerForActivityResult
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        val json = BackupManager.createBackup(this@MainActivity, appVersionName())
                        contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) } != null
                    } catch (_: Exception) {
                        false
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "Settings backed up" else "Couldn't save the backup",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    private val restoreLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            lifecycleScope.launch {
                val message = withContext(Dispatchers.IO) {
                    try {
                        val json = contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                            ?: return@withContext "Couldn't read that file"
                        val r = BackupManager.restoreBackup(this@MainActivity, json)
                        "Restored ${r.settings} settings, ${r.songTimings} song timings " +
                            "and ${r.pickedLyrics} picked lyrics"
                    } catch (e: IllegalArgumentException) {
                        e.message ?: "That file isn't an Auto Lyrics backup."
                    } catch (_: Exception) {
                        "Couldn't restore that backup"
                    }
                }
                mediaTracker.reloadSongOffset()
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                recreate()   // reload the screen with the restored settings
            }
        }

    // ---- Update checker ----
    private lateinit var updateBanner: LinearLayout
    private lateinit var tvUpdateText: TextView
    private lateinit var btnUpdateInstall: Button
    private var updateDownloading = false
    private var installAfterPermission: UpdateChecker.UpdateInfo? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* nothing else to do */ }

    private fun setupUpdateChecker() {
        updateBanner = findViewById(R.id.layout_update_banner)
        tvUpdateText = findViewById(R.id.tv_update_text)
        btnUpdateInstall = findViewById(R.id.btn_update_install)
        findViewById<Button>(R.id.btn_update_later).setOnClickListener {
            UpdateChecker.pendingUpdate(this)?.let { UpdateChecker.dismiss(this, it.version) }
            updateBanner.visibility = View.GONE
        }
        btnUpdateInstall.setOnClickListener {
            UpdateChecker.pendingUpdate(this, includeDismissed = true)?.let { startUpdate(it) }
        }
        findViewById<Button>(R.id.btn_check_updates).setOnClickListener { checkForUpdates(manual = true) }

        // Ask once for permission to show the "update available" notification (Android 13+)
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notification_permission", false)) {
            prefs.edit().putBoolean("asked_notification_permission", true).apply()
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        showUpdateBanner()
        if (UpdateChecker.isCheckDue(this)) checkForUpdates(manual = false)
        handleUpdateIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUpdateIntent(intent)
    }

    /** Opened from the "update available" notification: start the update straight away. */
    private fun handleUpdateIntent(intent: Intent?) {
        val i = intent ?: return
        if (!i.getBooleanExtra(UpdateChecker.EXTRA_START_UPDATE, false)) return
        i.removeExtra(UpdateChecker.EXTRA_START_UPDATE)
        UpdateChecker.pendingUpdate(this, includeDismissed = true)?.let { startUpdate(it) }
    }

    private fun showUpdateBanner() {
        if (updateDownloading) return
        val info = UpdateChecker.pendingUpdate(this)
        if (info == null) {
            updateBanner.visibility = View.GONE
            return
        }
        tvUpdateText.text = "Auto Lyrics ${info.version} is available"
        btnUpdateInstall.isEnabled = true
        updateBanner.visibility = View.VISIBLE
    }

    private fun checkForUpdates(manual: Boolean) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { Result.success(UpdateChecker.fetchNewer(this@MainActivity)) } catch (e: Exception) { Result.failure(e) }
            }
            val info = result.getOrNull()
            if (info != null) {
                if (manual) {
                    UpdateChecker.dismiss(this@MainActivity, "")   // un-dismiss so the banner shows
                }
                showUpdateBanner()
            } else if (manual) {
                val msg = if (result.isFailure) "Couldn't check for updates — are you online?"
                else "You're on the latest version (${UpdateChecker.installedVersion(this@MainActivity)})"
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startUpdate(info: UpdateChecker.UpdateInfo) {
        if (updateDownloading) return
        // Android needs permission for Auto Lyrics to install its own updates
        if (!packageManager.canRequestPackageInstalls()) {
            installAfterPermission = info
            AlertDialog.Builder(this)
                .setTitle("Allow updates")
                .setMessage("To install updates, allow Auto Lyrics to install apps on the next screen, then come back.")
                .setPositiveButton("Continue") { _, _ ->
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                    )
                }
                .setNegativeButton("Cancel") { _, _ -> installAfterPermission = null }
                .show()
            return
        }

        updateDownloading = true
        updateBanner.visibility = View.VISIBLE
        btnUpdateInstall.isEnabled = false
        tvUpdateText.text = "Downloading ${info.version}…"
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                UpdateChecker.downloadApk(this@MainActivity, info) { pct ->
                    runOnUiThread { tvUpdateText.text = "Downloading ${info.version}… $pct%" }
                }
            }
            updateDownloading = false
            if (file == null) {
                tvUpdateText.text = "Download failed — tap Update to try again"
                btnUpdateInstall.isEnabled = true
                return@launch
            }
            tvUpdateText.text = "Auto Lyrics ${info.version} is ready to install"
            btnUpdateInstall.isEnabled = true
            try {
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.updates", file)
                startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, "Couldn't open the installer", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    private lateinit var mediaTracker: MediaTracker
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var rootLayout: LinearLayout
    private lateinit var appBar: LinearLayout
    private lateinit var tvAppTitle: TextView
    private lateinit var tvAppSubtitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnPermission: Button
    private lateinit var ivAlbumArt: ImageView
    private lateinit var tvTrack: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvLyrics: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var delayBar: LinearLayout
    private lateinit var tvDelay: TextView
    private lateinit var divider: View
    private lateinit var fontSettingsPanel: LinearLayout
    private lateinit var tvFontSize: TextView
    private lateinit var switchAaKaraoke: SwitchCompat
    private lateinit var switchTranslation: SwitchCompat
    private lateinit var tvAaDelay: TextView
    private lateinit var btnJumpToCurrent: Button
    private lateinit var prefs: SharedPreferences
    private var lastScrolledIndex = -1
    private var currentColors: AlbumColors? = null
    private var lyricsFontSizeSp = 16
    private var lyricsFontFamily = "sans-serif"
    private var aaOffsetMs = 0L
    private var userScrolling = false
    private var userTouching = false

    private var plainScrollAnimator: ValueAnimator? = null
    private var lastPlainTrackTitle: String? = null

    private lateinit var btnTapSync: Button
    private lateinit var tvSyncStatus: TextView
    private var tapSyncActive = false
    private var tapSyncTargetLineIndex = -1
    private var tapSyncOffsets = mutableListOf<Long>()

    private val fontButtons = mutableMapOf<String, Button>()
    private val scrollResetRunnable = Runnable {
        userScrolling = false
        btnJumpToCurrent.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaTracker = MediaTracker.getInstance(this)
        prefs = getSharedPreferences("auto_lyrics_prefs", MODE_PRIVATE)

        rootLayout = findViewById(R.id.root_layout)
        appBar = findViewById(R.id.layout_app_bar)
        tvAppTitle = findViewById(R.id.tv_app_title)
        tvAppSubtitle = findViewById(R.id.tv_app_subtitle)
        tvStatus = findViewById(R.id.tv_status)
        btnPermission = findViewById(R.id.btn_permission)
        ivAlbumArt = findViewById(R.id.iv_album_art)
        tvTrack = findViewById(R.id.tv_track)
        tvSource = findViewById(R.id.tv_source)
        tvLyrics = findViewById(R.id.tv_lyrics)
        scrollView = findViewById(R.id.scroll_lyrics)
        delayBar = findViewById(R.id.layout_delay)
        tvDelay = findViewById(R.id.tv_delay)
        divider = findViewById(R.id.divider)

        ivAlbumArt.clipToOutline = true
        btnJumpToCurrent = findViewById(R.id.btn_jump_to_current)

        setupScrollDetection()

        btnPermission.setOnClickListener {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }

        findViewById<Button>(R.id.btn_delay_minus).setOnClickListener {
            mediaTracker.adjustOffset(-100)
        }
        findViewById<Button>(R.id.btn_delay_plus).setOnClickListener {
            mediaTracker.adjustOffset(100)
        }
        findViewById<Button>(R.id.btn_delay_reset).setOnClickListener {
            mediaTracker.resetOffset()
        }

        fontSettingsPanel = findViewById(R.id.layout_font_settings)
        tvFontSize = findViewById(R.id.tv_font_size)

        lyricsFontSizeSp = prefs.getInt("lyrics_font_size", 16)
        lyricsFontFamily = prefs.getString("lyrics_font_family", "sans-serif") ?: "sans-serif"

        applyFontSettings()

        findViewById<ImageButton>(R.id.btn_settings_toggle).setOnClickListener {
            fontSettingsPanel.visibility = if (fontSettingsPanel.visibility == View.VISIBLE)
                View.GONE else View.VISIBLE
        }

        findViewById<Button>(R.id.btn_performance_mode).setOnClickListener {
            startActivity(Intent(this, PerformanceActivity::class.java))
        }

        findViewById<Button>(R.id.btn_font_size_minus).setOnClickListener {
            if (lyricsFontSizeSp > 12) {
                lyricsFontSizeSp -= 2
                saveFontSettings()
                applyFontSettings()
            }
        }
        findViewById<Button>(R.id.btn_font_size_plus).setOnClickListener {
            if (lyricsFontSizeSp < 28) {
                lyricsFontSizeSp += 2
                saveFontSettings()
                applyFontSettings()
            }
        }

        val btnSans = findViewById<Button>(R.id.btn_font_sans)
        val btnSerif = findViewById<Button>(R.id.btn_font_serif)
        val btnMono = findViewById<Button>(R.id.btn_font_mono)
        val btnCursive = findViewById<Button>(R.id.btn_font_cursive)

        fontButtons["sans-serif"] = btnSans
        fontButtons["serif"] = btnSerif
        fontButtons["monospace"] = btnMono
        fontButtons["cursive"] = btnCursive

        btnSans.setOnClickListener { selectFont("sans-serif") }
        btnSerif.setOnClickListener { selectFont("serif") }
        btnMono.setOnClickListener { selectFont("monospace") }
        btnCursive.setOnClickListener { selectFont("cursive") }

        updateFontButtonHighlights()

        switchAaKaraoke = findViewById(R.id.switch_aa_karaoke)
        tvAaDelay = findViewById(R.id.tv_aa_delay)

        switchAaKaraoke.isChecked = prefs.getBoolean("aa_karaoke_enabled", true)
        aaOffsetMs = prefs.getLong("aa_offset_ms", 0L)
        updateAaDelayDisplay()

        switchAaKaraoke.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("aa_karaoke_enabled", isChecked).apply()
        }

        findViewById<Button>(R.id.btn_music_apps).setOnClickListener { showMusicAppsDialog() }
        findViewById<Button>(R.id.btn_lyrics_sources).setOnClickListener { showLyricsSourcesDialog() }
        setupUpdateChecker()
        val switchLearn = findViewById<SwitchCompat>(R.id.switch_aa_learn_delay)
        switchLearn.isChecked = CarDelayLearner.isEnabled(this)
        switchLearn.setOnCheckedChangeListener { _, isChecked -> CarDelayLearner.setEnabled(this, isChecked) }
        findViewById<Button>(R.id.btn_backup).setOnClickListener {
            backupLauncher.launch("auto-lyrics-backup.json")
        }
        findViewById<Button>(R.id.btn_restore).setOnClickListener {
            restoreLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        findViewById<Button>(R.id.btn_wrong_lyrics).setOnClickListener { showWrongLyricsPicker() }
        findViewById<Button>(R.id.btn_clear_cache).setOnClickListener { confirmClearCache() }

        val switchAaBigLyrics = findViewById<SwitchCompat>(R.id.switch_aa_big_lyrics)
        switchAaBigLyrics.isChecked = prefs.getBoolean("aa_big_lyrics", true)
        switchAaBigLyrics.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("aa_big_lyrics", isChecked).apply()
        }

        switchTranslation = findViewById(R.id.switch_translation)
        switchTranslation.isChecked = prefs.getBoolean("translation_enabled", false)
        switchTranslation.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("translation_enabled", isChecked).apply()
        }

        findViewById<Button>(R.id.btn_aa_delay_minus).setOnClickListener {
            aaOffsetMs -= 100
            prefs.edit().putLong("aa_offset_ms", aaOffsetMs).apply()
            updateAaDelayDisplay()
        }
        findViewById<Button>(R.id.btn_aa_delay_plus).setOnClickListener {
            aaOffsetMs += 100
            prefs.edit().putLong("aa_offset_ms", aaOffsetMs).apply()
            updateAaDelayDisplay()
        }
        findViewById<Button>(R.id.btn_aa_delay_reset).setOnClickListener {
            aaOffsetMs = 0L
            prefs.edit().putLong("aa_offset_ms", 0L).apply()
            updateAaDelayDisplay()
        }

        btnTapSync = findViewById(R.id.btn_tap_sync)
        tvSyncStatus = findViewById(R.id.tv_sync_status)

        btnTapSync.setOnClickListener { onTapSyncPressed() }

        findViewById<Button>(R.id.btn_quick_minus_1s).setOnClickListener {
            mediaTracker.adjustOffset(-1000)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }
        findViewById<Button>(R.id.btn_quick_minus_half).setOnClickListener {
            mediaTracker.adjustOffset(-500)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }
        findViewById<Button>(R.id.btn_quick_plus_half).setOnClickListener {
            mediaTracker.adjustOffset(500)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }
        findViewById<Button>(R.id.btn_quick_plus_1s).setOnClickListener {
            mediaTracker.adjustOffset(1000)
            showSyncStatus("Offset: ${formatOffset(mediaTracker.state.value.offsetMs)}")
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                mediaTracker.state.collect { state ->
                    updatePermissionUi()
                    updateDelayDisplay(state.offsetMs)
                    updateAlbumArt(state)
                    applyThemeColors(state.albumColors)
                    updateFadedBackground(state)

                    if (state.track != null) {
                        val artistText = if (state.track.artist.isNotBlank())
                            state.track.artist else "Unknown Artist"
                        tvTrack.text = "${state.track.title}\n$artistText"
                        tvTrack.visibility = View.VISIBLE
                    } else {
                        tvTrack.text = ""
                        tvTrack.visibility = View.GONE
                    }

                    if (state.source.isNotBlank() || state.isOffline) {
                        val base = if (state.detectedLanguage != null) {
                            "${state.source} · ${state.detectedLanguage}→en"
                        } else state.source
                        // Offline badge: saved lyrics still work, new songs load when the signal returns
                        val srcText = if (state.isOffline) {
                            if (base.isBlank()) "Offline" else "$base · Offline"
                        } else base
                        tvSource.text = srcText
                        tvSource.visibility = View.VISIBLE
                    } else {
                        tvSource.visibility = View.GONE
                    }

                    if (state.status != LyricsStatus.PLAIN_ONLY) {
                        stopPlainScroll()
                    } else {
                        plainScrollAnimator?.let { anim ->
                            if (state.isPlaying && anim.isPaused) anim.resume()
                            else if (!state.isPlaying && anim.isRunning) anim.pause()
                        }
                    }

                    when (state.status) {
                        LyricsStatus.NO_MEDIA -> {
                            tvLyrics.text = "Play a song to see lyrics here.\n\nLyrics will also appear on Android Auto."
                        }
                        LyricsStatus.LOADING -> {
                            tvLyrics.text = "Loading lyrics…"
                        }
                        LyricsStatus.NOT_FOUND -> {
                            tvLyrics.text = "No lyrics found for this track."
                        }
                        LyricsStatus.ERROR -> {
                            tvLyrics.text = if (state.waitingForSignal)
                                "No signal right now.\nLyrics will load automatically when you're back online."
                            else "Error loading lyrics.\nCheck your internet connection."
                        }
                        LyricsStatus.FOUND -> {
                            renderSyncedLyrics(state)
                        }
                        LyricsStatus.PLAIN_ONLY -> {
                            stopPlainScroll()
                            val hasTrans = state.translatedLines != null
                            val sb = SpannableStringBuilder()
                            sb.append("ℹ  Lyrics are not synced to playback\n\n")
                            sb.append("─────────────────────\n\n")
                            val dimColor = state.albumColors?.textDim ?: DEFAULT_DIM
                            state.lines.forEachIndexed { i, line ->
                                sb.append("${line.text}\n")
                                if (hasTrans) {
                                    val tl = state.translatedLines?.getOrNull(i)
                                    if (!tl.isNullOrBlank()) {
                                        val tlStart = sb.length
                                        sb.append("$tl\n")
                                        sb.setSpan(
                                            RelativeSizeSpan(0.8f),
                                            tlStart, sb.length,
                                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                                        )
                                        sb.setSpan(
                                            ForegroundColorSpan(dimColor),
                                            tlStart, sb.length,
                                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                                        )
                                    }
                                }
                                sb.append("\n")
                            }
                            tvLyrics.text = sb
                            startPlainScroll(state)
                        }
                    }
                }
            }
        }
    }

    private fun updateAlbumArt(state: LyricsState) {
        val art = state.albumArt
        if (art != null) {
            ivAlbumArt.setImageBitmap(art)
            ivAlbumArt.visibility = View.VISIBLE
        } else {
            ivAlbumArt.setImageDrawable(null)
            ivAlbumArt.visibility = View.GONE
        }
    }

    /** "Wrong lyrics?": search more widely and let the user pick the right lyrics for this song. */
    private fun showWrongLyricsPicker() {
        val track = mediaTracker.state.value.track
        if (track == null) {
            Toast.makeText(this, "Play a song first", Toast.LENGTH_SHORT).show()
            return
        }
        val searching = AlertDialog.Builder(this)
            .setTitle("Searching…")
            .setMessage("Looking for other lyrics for \"${track.title}\"")
            .setNegativeButton("Cancel", null)
            .show()

        lifecycleScope.launch {
            val candidates = mediaTracker.findLyricsCandidates()
            if (!searching.isShowing) return@launch
            searching.dismiss()

            val builder = AlertDialog.Builder(this@MainActivity)
                .setTitle("Pick the right lyrics")
                .setNeutralButton("Use automatic") { _, _ -> mediaTracker.useAutomaticLyrics() }
                .setNegativeButton("Cancel", null)

            if (candidates.isEmpty()) {
                builder.setMessage("No other lyrics found for this song.").show()
                return@launch
            }

            val labels = candidates.map { c ->
                val kind = when (c.synced) {
                    true -> "synced"
                    false -> "not synced"
                    null -> "?"
                }
                val time = if (c.durationSec > 0) " · %d:%02d".format(c.durationSec / 60, c.durationSec % 60) else ""
                "${c.title} — ${c.artist}\n${c.source} · $kind$time"
            }.toTypedArray()

            builder.setItems(labels) { _, which ->
                mediaTracker.applyLyricsCandidate(candidates[which]) { ok ->
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "Lyrics saved for this song" else "Couldn't load those lyrics, try another",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.show()
        }
    }

    private fun confirmClearCache() {
        AlertDialog.Builder(this)
            .setTitle("Clear saved lyrics?")
            .setMessage("Saved lyrics will be downloaded again when songs play. " +
                "Lyrics you picked with \"Wrong lyrics?\" are kept.")
            .setPositiveButton("Clear") { _, _ ->
                lifecycleScope.launch {
                    val n = mediaTracker.clearSavedLyrics()
                    Toast.makeText(this@MainActivity, "Cleared $n saved songs", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * "Lyrics sources": tick which sources to use and move them up/down to set the
     * order they're tried in. "Test" shows what each source finds for the song playing.
     */
    private fun showLyricsSourcesDialog() {
        val order = LyricsSource.ordered(this).toMutableList()
        val disabled = LyricsSource.disabled(this).toMutableSet()
        val dp = resources.displayMetrics.density

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), 0)
        }

        fun render() {
            list.removeAllViews()
            order.forEachIndexed { index, source ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
                }
                val check = CheckBox(this).apply {
                    text = "${index + 1}. ${source.label}\n${source.description}"
                    textSize = 13f
                    isChecked = source !in disabled
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnCheckedChangeListener { _, on -> if (on) disabled.remove(source) else disabled.add(source) }
                }
                fun arrow(label: String, enabled: Boolean, onClick: () -> Unit) = Button(this).apply {
                    text = label
                    textSize = 16f
                    isEnabled = enabled
                    minWidth = 0
                    minimumWidth = 0
                    layoutParams = LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt())
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener { onClick() }
                }
                row.addView(check)
                row.addView(arrow("▲", index > 0) {
                    order.add(index - 1, order.removeAt(index)); render()
                })
                row.addView(arrow("▼", index < order.size - 1) {
                    order.add(index + 1, order.removeAt(index)); render()
                })
                list.addView(row)
            }
        }
        render()

        val dialog = AlertDialog.Builder(this)
            .setTitle("Lyrics sources")
            .setMessage("Tried from the top until one has synced lyrics. Untick any you don't want.")
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("Save") { _, _ ->
                if (disabled.size == order.size) {
                    Toast.makeText(this, "Keep at least one source ticked", Toast.LENGTH_SHORT).show()
                } else {
                    LyricsSource.save(this, order, disabled)
                    Toast.makeText(this, "Lyrics sources saved", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Test", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            // "Test" doesn't close the list
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { testLyricsSources() }
        }
        dialog.show()
    }

    /** Asks every source for the song playing now and shows what each one found. */
    private fun testLyricsSources() {
        val track = mediaTracker.state.value.track
        if (track == null) {
            Toast.makeText(this, "Play a song first, then test", Toast.LENGTH_SHORT).show()
            return
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("Testing sources…")
            .setMessage("Asking every source for \"${track.title}\". Some can take up to 20 seconds.")
            .setNegativeButton("Cancel", null)
            .show()
        lifecycleScope.launch {
            val results = mediaTracker.testSources()
            if (!progress.isShowing) return@launch
            progress.dismiss()
            val text = results.joinToString("\n\n") { (source, result) -> "${source.label}\n$result" }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("${track.title} — ${track.artist}")
                .setMessage(text.ifBlank { "No results" })
                .setPositiveButton("OK", null)
                .show()
        }
    }

    /** Tick-list of every app that has played audio; unticked apps are ignored. */
    private fun showMusicAppsDialog() {
        val seen = AppFilter.seen(this)
        if (seen.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Music apps")
                .setMessage("No music apps found yet. Play something in each app you use " +
                    "(e.g. Spotify, Metrolist), then come back here.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val pm = packageManager
        val apps = seen.map { pkg ->
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) {
                pkg
            }
            pkg to label
        }.sortedBy { it.second.lowercase() }

        val ignored = AppFilter.ignored(this).toMutableSet()
        val labels = apps.map { it.second }.toTypedArray()
        val checked = apps.map { it.first !in ignored }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle("Follow these apps")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Save") { _, _ ->
                val newIgnored = apps.filterIndexed { i, _ -> !checked[i] }.map { it.first }.toSet()
                AppFilter.setIgnored(this, newIgnored)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var bgArtSource: Bitmap? = null
    private var bgColorsSource: AlbumColors? = null
    private var bgBlurred: Bitmap? = null

    /**
     * Full-screen background: the album art, blurred and faded behind a
     * see-through wash of the album's own colours. Falls back to the plain
     * colour gradient when there is no art.
     */
    private fun updateFadedBackground(state: LyricsState) {
        val art = state.albumArt
        val colors = state.albumColors
        if (art === bgArtSource && colors == bgColorsSource) return
        bgColorsSource = colors

        if (art == null) {
            bgArtSource = null
            bgBlurred = null
            currentColors = null            // let applyThemeColors repaint next time
            applyThemeColors(colors)
            return
        }

        if (art !== bgArtSource) {
            bgArtSource = art
            bgBlurred = blurForBackground(art)
        }
        val blurred = bgBlurred ?: return

        val top = colors?.dominant ?: Color.BLACK
        val bottom = colors?.dominantDark ?: Color.BLACK
        val wash = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(setAlpha(top, 0.55f), setAlpha(bottom, 0.85f))
        )
        val artLayer = BitmapDrawable(resources, blurred).apply { isFilterBitmap = true }
        rootLayout.background = LayerDrawable(arrayOf(artLayer, wash))

        // Let the art show faintly through the top and bottom bars too
        appBar.setBackgroundColor(setAlpha(lighten(top, 1.3f), 0.6f))
        delayBar.setBackgroundColor(setAlpha(lighten(bottom, 1.2f), 0.6f))
    }

    /** Crop to the screen's shape, shrink right down, then scale back up = soft blur. */
    private fun blurForBackground(src: Bitmap): Bitmap? {
        return try {
            val dm = resources.displayMetrics
            val screenRatio = dm.heightPixels.toFloat() / dm.widthPixels.coerceAtLeast(1)
            var cropW = src.width
            var cropH = (cropW * screenRatio).toInt()
            if (cropH > src.height) {
                cropH = src.height
                cropW = (cropH / screenRatio).toInt().coerceAtLeast(1)
            }
            val x = (src.width - cropW) / 2
            val y = (src.height - cropH) / 2
            val cropped = Bitmap.createBitmap(src, x, y, cropW, cropH)
            val tinyW = 18
            val tinyH = (tinyW * screenRatio).toInt().coerceAtLeast(1)
            val tiny = Bitmap.createScaledBitmap(cropped, tinyW, tinyH, true)
            val soft = Bitmap.createScaledBitmap(tiny, tinyW * 6, tinyH * 6, true)
            Bitmap.createScaledBitmap(soft, tinyW * 18, tinyH * 18, true)
        } catch (_: Exception) {
            null
        }
    }

    private fun applyThemeColors(colors: AlbumColors?) {
        if (colors == currentColors) return
        currentColors = colors

        if (colors != null) {
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(colors.dominant, colors.dominantDark)
            )
            rootLayout.background = gradient

            appBar.setBackgroundColor(lighten(colors.dominant, 1.3f))
            delayBar.setBackgroundColor(lighten(colors.dominantDark, 1.2f))
            divider.setBackgroundColor(lighten(colors.dominant, 1.8f))

            tvAppTitle.setTextColor(colors.textPrimary)
            tvAppSubtitle.setTextColor(colors.textDim)
            tvTrack.setTextColor(colors.vibrant)
            tvLyrics.setTextColor(colors.textPrimary)
        } else {
            rootLayout.setBackgroundColor(DEFAULT_BG)
            appBar.setBackgroundColor(DEFAULT_APP_BAR)
            delayBar.setBackgroundColor(DEFAULT_DELAY_BAR)
            divider.setBackgroundColor(DEFAULT_DIVIDER)

            tvAppTitle.setTextColor(Color.parseColor("#E0E0FF"))
            tvAppSubtitle.setTextColor(Color.parseColor("#8888AA"))
            tvTrack.setTextColor(Color.parseColor("#BB86FC"))
            tvLyrics.setTextColor(Color.parseColor("#CCCCDD"))
        }
    }

    private fun lighten(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun updateDelayDisplay(offsetMs: Long) {
        val sign = when {
            offsetMs > 0 -> "+"
            else -> ""
        }
        tvDelay.text = "This song: ${sign}${offsetMs}ms"
    }

    private fun renderSyncedLyrics(state: LyricsState) {
        val ssb = SpannableStringBuilder()
        val hasKaraoke = state.lines.any { it.words.isNotEmpty() }
        val colors = state.albumColors
        val highlightColor = colors?.vibrant ?: DEFAULT_HIGHLIGHT
        val highlightBg = setAlpha(highlightColor, 0.2f)
        val dimColor = colors?.textDim ?: DEFAULT_DIM

        state.lines.forEachIndexed { i, line ->
            val isCurrentLine = i == state.currentIndex
            val lineStart = ssb.length

            if (isCurrentLine) {
                ssb.append("▶  ")
            } else {
                ssb.append("    ")
            }

            if (isCurrentLine && hasKaraoke && line.words.isNotEmpty()) {
                line.words.forEachIndexed { wi, word ->
                    val wordStart = ssb.length
                    ssb.append(word.text)
                    val wordEnd = ssb.length

                    if (wi == state.currentWordIndex) {
                        ssb.setSpan(
                            StyleSpan(Typeface.BOLD),
                            wordStart, wordEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        ssb.setSpan(
                            ForegroundColorSpan(highlightColor),
                            wordStart, wordEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        ssb.setSpan(
                            BackgroundColorSpan(highlightBg),
                            wordStart, wordEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }

                    if (wi < line.words.size - 1) ssb.append(" ")
                }
                ssb.setSpan(
                    StyleSpan(Typeface.BOLD),
                    lineStart, ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else {
                ssb.append(line.text)
                if (isCurrentLine) {
                    ssb.setSpan(
                        StyleSpan(Typeface.BOLD),
                        lineStart, ssb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }

            if (!isCurrentLine) {
                ssb.setSpan(
                    ForegroundColorSpan(dimColor),
                    lineStart, ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            val translatedLine = state.translatedLines?.getOrNull(i)
            if (!translatedLine.isNullOrBlank()) {
                ssb.append("\n")
                val tlStart = ssb.length
                ssb.append("    $translatedLine")
                ssb.setSpan(
                    RelativeSizeSpan(0.8f),
                    tlStart, ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                ssb.setSpan(
                    ForegroundColorSpan(dimColor),
                    tlStart, ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            ssb.append("\n\n")
        }

        tvLyrics.text = ssb

        if (state.currentIndex != lastScrolledIndex && state.currentIndex >= 0) {
            lastScrolledIndex = state.currentIndex
            if (!userScrolling) {
                autoScrollToCurrentLine(state.currentIndex, state.lines.size)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionUi()
        // Back from the "install unknown apps" settings screen: carry on with the update
        installAfterPermission?.let { info ->
            if (packageManager.canRequestPackageInstalls()) {
                installAfterPermission = null
                startUpdate(info)
            }
        }
        if (::updateBanner.isInitialized) showUpdateBanner()
        // The car delay may have been learned while the app was in the background
        aaOffsetMs = prefs.getLong("aa_offset_ms", 0L)
        updateAaDelayDisplay()
    }

    override fun onDestroy() {
        stopPlainScroll()
        super.onDestroy()
    }

    private fun updatePermissionUi() {
        val enabled = isNotificationListenerEnabled()
        if (enabled) {
            tvStatus.visibility = View.GONE
            btnPermission.visibility = View.GONE
        } else {
            tvStatus.text = "⚠  Notification access required"
            tvStatus.setBackgroundResource(R.drawable.bg_status_warn)
            tvStatus.visibility = View.VISIBLE
            btnPermission.visibility = View.VISIBLE
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        )
        val component = ComponentName(this, MediaListenerService::class.java)
        return flat?.contains(component.flattenToString()) == true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupScrollDetection() {
        scrollView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    userTouching = true
                    handler.removeCallbacks(scrollResetRunnable)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    userTouching = false
                    if (userScrolling) {
                        handler.removeCallbacks(scrollResetRunnable)
                        handler.postDelayed(scrollResetRunnable, 8000)
                    }
                }
            }
            false
        }

        scrollView.setOnScrollChangeListener { _, _, _, _, _ ->
            if (userTouching && !userScrolling) {
                userScrolling = true
                btnJumpToCurrent.visibility = View.VISIBLE
            }
        }

        btnJumpToCurrent.setOnClickListener {
            userScrolling = false
            btnJumpToCurrent.visibility = View.GONE
            handler.removeCallbacks(scrollResetRunnable)
            val state = mediaTracker.state.value
            if (state.currentIndex >= 0) {
                lastScrolledIndex = state.currentIndex
                autoScrollToCurrentLine(state.currentIndex, state.lines.size)
            }
        }
    }

    private fun autoScrollToCurrentLine(currentIndex: Int, totalLines: Int) {
        if (totalLines == 0) return
        scrollView.post {
            val targetY = (currentIndex.toFloat() / totalLines * tvLyrics.height).toInt()
            val offset = scrollView.height / 3
            scrollView.smoothScrollTo(0, maxOf(0, targetY - offset))
        }
    }

    private fun updateAaDelayDisplay() {
        val sign = if (aaOffsetMs > 0) "+" else ""
        tvAaDelay.text = "${sign}${aaOffsetMs}ms"
    }

    private fun selectFont(family: String) {
        lyricsFontFamily = family
        saveFontSettings()
        applyFontSettings()
        updateFontButtonHighlights()
    }

    private fun saveFontSettings() {
        prefs.edit()
            .putInt("lyrics_font_size", lyricsFontSizeSp)
            .putString("lyrics_font_family", lyricsFontFamily)
            .apply()
    }

    private fun applyFontSettings() {
        tvLyrics.textSize = lyricsFontSizeSp.toFloat()
        tvLyrics.typeface = Typeface.create(lyricsFontFamily, Typeface.NORMAL)
        tvFontSize.text = "${lyricsFontSizeSp}sp"
    }

    private fun updateFontButtonHighlights() {
        val selectedTint = Color.parseColor("#3A3A5E")
        val normalTint = Color.parseColor("#2A2A3E")
        fontButtons.forEach { (family, button) ->
            button.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (family == lyricsFontFamily) selectedTint else normalTint
            )
        }
    }

    private fun onTapSyncPressed() {
        val state = mediaTracker.state.value
        if (state.status != LyricsStatus.FOUND || !state.isPlaying) {
            showSyncStatus("Play a synced song first")
            return
        }

        if (!tapSyncActive) {
            tapSyncActive = true
            tapSyncOffsets.clear()
            val nextIdx = (state.currentIndex + 1).coerceAtMost(state.lines.size - 1)
            tapSyncTargetLineIndex = nextIdx
            setTapSyncActiveStyle(true)
            btnTapSync.text = "⏎  TAP when you hear it (1/3)"
            val lineText = state.lines.getOrNull(nextIdx)?.text?.take(60) ?: "…"
            showSyncStatus("Listen for:\n\"$lineText\"")
        } else {
            val targetLine = state.lines.getOrNull(tapSyncTargetLineIndex)
            if (targetLine != null && targetLine.timeMs > 0) {
                val rawPos = getCurrentRawPositionMs()
                val offset = rawPos - targetLine.timeMs
                tapSyncOffsets.add(offset)
            }

            if (tapSyncOffsets.size >= 3) {
                val avgOffset = tapSyncOffsets.average().toLong()
                mediaTracker.setOffset(avgOffset)
                showSyncStatus("Synced! Offset: ${formatOffset(avgOffset)}")
                tapSyncActive = false
                setTapSyncActiveStyle(false)
                btnTapSync.text = "Tap to Sync"
            } else {
                tapSyncTargetLineIndex = (tapSyncTargetLineIndex + 1).coerceAtMost(state.lines.size - 1)
                btnTapSync.text = "⏎  TAP when you hear it (${tapSyncOffsets.size + 1}/3)"
                val lineText = state.lines.getOrNull(tapSyncTargetLineIndex)?.text?.take(60) ?: "…"
                showSyncStatus("Listen for:\n\"$lineText\"")
            }
        }
    }

    private fun setTapSyncActiveStyle(active: Boolean) {
        if (active) {
            btnTapSync.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#4A2A6E")
            )
            btnTapSync.setTextColor(Color.parseColor("#EEDDFF"))
        } else {
            btnTapSync.backgroundTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor("#2A2A3E")
            )
            btnTapSync.setTextColor(Color.parseColor("#CCCCDD"))
        }
    }

    private fun getCurrentRawPositionMs(): Long {
        return try {
            mediaTracker.getCurrentPositionMs() - mediaTracker.state.value.offsetMs
        } catch (_: Exception) { 0L }
    }

    private val hideSyncStatusRunnable = Runnable {
        if (!tapSyncActive) {
            tvSyncStatus.visibility = View.GONE
        }
    }

    private fun showSyncStatus(text: String) {
        tvSyncStatus.text = text
        tvSyncStatus.visibility = View.VISIBLE
        handler.removeCallbacks(hideSyncStatusRunnable)
        handler.postDelayed(hideSyncStatusRunnable, 8000)
    }

    private fun formatOffset(ms: Long): String {
        val sign = if (ms >= 0) "+" else ""
        return "${sign}${ms}ms"
    }

    private fun startPlainScroll(state: LyricsState) {
        val durationMs = state.track?.durationMs ?: 0
        if (durationMs <= 0 || state.lines.isEmpty()) {
            scrollView.scrollTo(0, 0)
            return
        }

        val trackTitle = state.track?.title
        val isNewTrack = trackTitle != lastPlainTrackTitle
        lastPlainTrackTitle = trackTitle

        tvLyrics.post {
            val maxScroll = tvLyrics.height - scrollView.height
            if (maxScroll <= 0) return@post

            val posMs = try {
                mediaTracker.getCurrentPositionMs().coerceAtLeast(0)
            } catch (_: Exception) { 0L }
            val remainingMs = (durationMs - posMs).coerceAtLeast(0)
            val startFraction = posMs.toFloat() / durationMs
            val startScrollY = (startFraction * maxScroll).toInt().coerceIn(0, maxScroll)

            if (isNewTrack || !userScrolling) {
                scrollView.scrollTo(0, startScrollY)
            }

            plainScrollAnimator?.cancel()
            plainScrollAnimator = ValueAnimator.ofInt(startScrollY, maxScroll).apply {
                duration = remainingMs
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    if (!userScrolling) {
                        scrollView.scrollTo(0, anim.animatedValue as Int)
                    }
                }
                start()
                if (!state.isPlaying) pause()
            }
        }
    }

    private fun stopPlainScroll() {
        plainScrollAnimator?.cancel()
        plainScrollAnimator = null
        lastPlainTrackTitle = null
    }

    companion object {
        private val DEFAULT_BG = Color.parseColor("#121212")
        private val DEFAULT_APP_BAR = Color.parseColor("#1E1E2E")
        private val DEFAULT_DELAY_BAR = Color.parseColor("#1A1A2A")
        private val DEFAULT_DIVIDER = Color.parseColor("#2A2A3A")
        private val DEFAULT_HIGHLIGHT = Color.parseColor("#FFD54F")
        private val DEFAULT_DIM = Color.parseColor("#99FFFFFF")

        private fun setAlpha(color: Int, alpha: Float): Int {
            val a = (alpha * 255).toInt().coerceIn(0, 255)
            return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
        }
    }
}
