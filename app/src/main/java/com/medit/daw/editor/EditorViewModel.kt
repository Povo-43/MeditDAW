package com.medit.daw.editor

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.medit.daw.audio.AudioExporter
import com.medit.daw.audio.AudioExportFormat
import com.medit.daw.audio.LibraryFont
import com.medit.daw.audio.MultiAudioEngine
import com.medit.daw.audio.PlaybackEngine
import com.medit.daw.audio.Sf2Source
import com.medit.daw.audio.SoundFontLoader
import com.medit.daw.audio.SoundFont
import com.medit.daw.audio.SoundFontPreset
import com.medit.daw.audio.TrackAudioStatus
import com.medit.daw.data.AutosaveData
import com.medit.daw.data.EditorPrefs
import com.medit.daw.data.ProjectRepository
import com.medit.daw.data.ProjectSummary
import com.medit.daw.data.ViewportState
import com.medit.daw.data.WorkspaceState
import com.medit.daw.midi.MidiDeviceOption
import com.medit.daw.midi.MidiFile
import com.medit.daw.midi.MidiInputEvent
import com.medit.daw.midi.MidiInputManager
import com.medit.daw.model.GridUnit
import com.medit.daw.model.MidiMeta
import com.medit.daw.model.Note
import com.medit.daw.model.Project
import com.medit.daw.model.RawEvent
import com.medit.daw.model.TimeSignature
import com.medit.daw.model.TempoPoint
import com.medit.daw.model.TimeSignaturePoint
import com.medit.daw.model.Track
import com.medit.daw.model.noteName
import com.medit.daw.model.snapTick
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.medit.daw.R

// Only guards against runaway copies; the real ceiling for a bank is its
// decoded sample size, which SoundFontLoader derives from the app heap.
private const val MAX_SOUNDFONT_FILE_BYTES = 1L * 1024 * 1024 * 1024

enum class HoverZone { EMPTY, NOTE_BODY, NOTE_START, NOTE_END }

data class HoverInfo(
    val xPx: Float,
    val yPx: Float,
    val pitch: Int,
    val tick: Int,
    val snappedTick: Int,
    val barBeatLabel: String,
    val zone: HoverZone,
    val noteId: Long?,
    val notePitch: Int?,
    val noteStart: Int?,
    val noteDuration: Int?,
    val ghostStart: Int,
    val ghostPitch: Int,
    val ghostDurationTicks: Int,
    val stylus: Boolean,
)

sealed interface AutosaveState {
    data object Idle : AutosaveState
    data object Saving : AutosaveState
    data class Saved(val atMillis: Long) : AutosaveState
    data class Failed(val message: String) : AutosaveState
}

sealed interface BootState {
    data object Loading : BootState
    data class Ready(val restored: Boolean) : BootState
    data class Failed(val message: String) : BootState
}

data class BusyState(
    val importing: Boolean = false,
    val exporting: Boolean = false,
    val soundFont: Boolean = false,
)

/** One entry in the tab bar. */
data class TabInfo(
    val id: String,
    val title: String,
    val active: Boolean,
    val noteCount: Int,
)

/** USB / BLE MIDI keyboard status for the input dialog and top bar. */
data class MidiUiState(
    val supported: Boolean = true,
    val devices: List<MidiDeviceOption> = emptyList(),
    val connectedName: String? = null,
    val recording: Boolean = false,
) {
    val connected: Boolean get() = connectedName != null
}

/** Commands that need a host Activity (SAF pickers, share sheet). */
sealed interface UiCommand {
    data object ImportMidi : UiCommand
    data object ExportMidi : UiCommand
    data class ExportAudio(val format: AudioExportFormat) : UiCommand
    data class ExportTrackAudio(val trackIndex: Int, val format: AudioExportFormat) : UiCommand
    data class ExportTrackMidi(val trackIndex: Int) : UiCommand
    data class Share(val uri: Uri, val mimeType: String, val title: String) : UiCommand
}

/** Commands handled inside the piano-roll composable. */
sealed interface ViewCommand {
    data object ZoomIn : ViewCommand
    data object ZoomOut : ViewCommand
    data object Fit : ViewCommand
    data class ScrollBars(val delta: Int) : ViewCommand
}

data class EditorUiState(
    val project: Project?,
    val selection: Set<Long>,
    val prefs: EditorPrefs,
    val viewport: ViewportState,
    val viewportEpoch: Int,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val autosave: AutosaveState,
    val boot: BootState,
    val audio: Map<Int, TrackAudioStatus>,
    val isPlaying: Boolean,
    val busy: BusyState,
    val trackPickerVisible: Boolean,
    val soundFontCustom: Boolean,
    val soundFontFileName: String?,
    val tabs: List<TabInfo>,
    val midi: MidiUiState,
    val projects: List<ProjectSummary>,
    val projectsLoading: Boolean,
)

class EditorViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application
    private val audio = MultiAudioEngine(application)
    private val playback = PlaybackEngine(audio)

    private val _project = MutableStateFlow<Project?>(null)
    private val _selection = MutableStateFlow<Set<Long>>(emptySet())
    private val _prefs = MutableStateFlow(EditorPrefs())
    private val _viewport = MutableStateFlow(ViewportState())
    private val _viewportEpoch = MutableStateFlow(0)
    private val _hover = MutableStateFlow<HoverInfo?>(null)
    private val _undoCount = MutableStateFlow(0)
    private val _redoCount = MutableStateFlow(0)
    private val _autosave = MutableStateFlow<AutosaveState>(AutosaveState.Idle)
    private val _boot = MutableStateFlow<BootState>(BootState.Loading)
    private val _busy = MutableStateFlow(BusyState())
    private val _trackPickerVisible = MutableStateFlow(false)
    /** Side panel (wide screens) / bottom tab bar (narrow screens) visibility. */
    private val _trackPanelVisible = MutableStateFlow(true)
    private val _soundFontCustom = MutableStateFlow(false)
    private val _soundFontFileName = MutableStateFlow<String?>(null)
    private val _inspectorNoteId = MutableStateFlow<Long?>(null)
    private val _tabs = MutableStateFlow<List<TabState>>(emptyList())
    private val _activeTabIndex = MutableStateFlow(0)
    private val _midiRecording = MutableStateFlow(false)
    private val _projectList = MutableStateFlow<List<ProjectSummary>>(emptyList())
    private val _projectsLoading = MutableStateFlow(false)
    private val _projectBrowserVisible = MutableStateFlow(false)
    private val messages = Channel<String>(Channel.BUFFERED)

    private val _uiCommands = MutableSharedFlow<UiCommand>(extraBufferCapacity = 8)
    private val _viewCommands = MutableSharedFlow<ViewCommand>(extraBufferCapacity = 16)

    val messageFlow = messages.receiveAsFlow()
    val hover: StateFlow<HoverInfo?> = _hover.asStateFlow()
    val inspectorNoteId: StateFlow<Long?> = _inspectorNoteId.asStateFlow()
    val audioStatus: StateFlow<Map<Int, TrackAudioStatus>> = audio.statuses

    private val _libraryFonts = MutableStateFlow(audio.libraryFonts())
    /** App-wide SoundFont library; refreshed on import / removal / assignment. */
    val libraryFonts: StateFlow<List<LibraryFont>> = _libraryFonts.asStateFlow()

    private fun refreshLibraryFonts() {
        _libraryFonts.value = audio.libraryFonts()
    }
    val uiCommands: SharedFlow<UiCommand> = _uiCommands.asSharedFlow()
    val viewCommands: SharedFlow<ViewCommand> = _viewCommands.asSharedFlow()
    val projectBrowserVisible: StateFlow<Boolean> = _projectBrowserVisible.asStateFlow()
    /** Whether the track list panel is visible (wide screens) / tab bar visible (narrow screens). */
    val trackPanelVisible: StateFlow<Boolean> = _trackPanelVisible.asStateFlow()

    private val midiInput = MidiInputManager(application)

    private val undoStack = ArrayDeque<EditSnapshot>()
    private val redoStack = ArrayDeque<EditSnapshot>()
    private var clipboard: List<Note> = emptyList()
    private var clipboardBaseTick = 0
    private var autosaveJob: Job? = null
    private var autosaveEnabled = false
    private var pendingImport: Uri? = null
    private val previewJobs = HashMap<Int, Job>()

    /** Pitches currently held down by an external keyboard while recording. */
    private val midiPendingNotes = HashMap<Int, MidiNoteStart>()
    private var midiRecordUndoPushed = false

    /** Wall-clock base for the stopped-transport recording cursor. */
    private var midiArmMillis = 0L
    /** Playhead position when recording was armed (or last seeked). */
    private var midiArmStartTick = 0.0

    /**
     * The recording clock: the playhead while playing, otherwise a real-time
     * cursor that advances from where recording was armed (or last seeked).
     * Notes land sequentially in time even when the transport is stopped —
     * gaps between phrases become rests.
     */
    private fun recordClockTick(): Double {
        if (playback.isPlaying.value) return playheadTick()
        val p = _project.value ?: return midiArmStartTick
        val tempo = p.tempoMap()
        val elapsedSec = (SystemClock.uptimeMillis() - midiArmMillis).coerceAtLeast(0L) / 1000.0
        val baseTick = midiArmStartTick.toInt().coerceAtLeast(0)
        return tempo.tickAtSeconds(tempo.secondsAt(baseTick) + elapsedSec)
    }

    private data class MidiNoteStart(val startTickRaw: Double, val velocity: Int)

    private data class EditSnapshot(
        val notes: List<Note>,
        val bpm: Double,
        val timeSignature: TimeSignature,
        val timeSignatures: List<TimeSignaturePoint>,
        val tempoChanges: List<TempoPoint>,
        val meta: MidiMeta,
    )

    /** A project open in a tab, together with its own editor history. */
    private data class TabState(
        val id: String,
        val project: Project,
        val selection: Set<Long>,
        val viewport: ViewportState,
        val undo: List<EditSnapshot>,
        val redo: List<EditSnapshot>,
        val clipboard: List<Note>,
        val clipboardBaseTick: Int,
    )

    private data class CoreState(
        val project: Project?,
        val selection: Set<Long>,
        val prefs: EditorPrefs,
        val viewport: ViewportState,
        val viewportEpoch: Int,
    )

    private data class MetaState(
        val canUndo: Boolean,
        val canRedo: Boolean,
        val autosave: AutosaveState,
        val boot: BootState,
        val busy: BusyState,
    )

    private data class RuntimeState(
        val audio: Map<Int, TrackAudioStatus>,
        val isPlaying: Boolean,
        val trackPickerVisible: Boolean,
        val soundFontCustom: Boolean,
        val soundFontFileName: String?,
    )

    private data class TabsState(
        val tabs: List<TabInfo>,
        val projects: List<ProjectSummary>,
        val loading: Boolean,
    )

    private data class MidiState(
        val supported: Boolean,
        val devices: List<MidiDeviceOption>,
        val connectedName: String?,
        val recording: Boolean,
    )

    private val coreFlow = combine(
        _project, _selection, _prefs, _viewport, _viewportEpoch
    ) { project, selection, prefs, viewport, epoch ->
        CoreState(project, selection, prefs, viewport, epoch)
    }

    private val metaFlow = combine(
        _undoCount, _redoCount, _autosave, _boot, _busy
    ) { undo, redo, autosave, boot, busy ->
        MetaState(undo > 0, redo > 0, autosave, boot, busy)
    }

    private val runtimeFlow = combine(
        audio.statuses,
        playback.isPlaying,
        _trackPickerVisible,
        _soundFontCustom,
        _soundFontFileName,
    ) { audioStatus, playing, picker, custom, fileName ->
        RuntimeState(audioStatus, playing, picker, custom, fileName)
    }

    // The active tab's live project overrides the stale snapshot so titles and
    // note counts in the tab bar update as the user edits.
    private val tabsFlow = combine(
        _tabs, _activeTabIndex, _project, _projectList, _projectsLoading
    ) { tabs, active, live, projects, loading ->
        TabsState(
            tabs = tabs.mapIndexed { i, tab ->
                val isActive = i == active
                TabInfo(
                    id = tab.id,
                    title = if (isActive && live != null) live.title else tab.project.title,
                    active = isActive,
                    noteCount = if (isActive && live != null) live.notes.size else tab.project.notes.size,
                )
            },
            projects = projects,
            loading = loading,
        )
    }

    private val midiFlow = combine(
        midiInput.devices, midiInput.connectedDeviceName, _midiRecording
    ) { devices, connected, recording ->
        MidiState(midiInput.supported, devices, connected, recording)
    }

    val uiState: StateFlow<EditorUiState> =
        combine(coreFlow, metaFlow, runtimeFlow, tabsFlow, midiFlow) { c, m, r, t, midi ->
            EditorUiState(
                project = c.project,
                selection = c.selection,
                prefs = c.prefs,
                viewport = c.viewport,
                viewportEpoch = c.viewportEpoch,
                canUndo = m.canUndo,
                canRedo = m.canRedo,
                autosave = m.autosave,
                boot = m.boot,
                audio = r.audio,
                isPlaying = r.isPlaying,
                busy = m.busy,
                trackPickerVisible = r.trackPickerVisible,
                soundFontCustom = r.soundFontCustom,
                soundFontFileName = r.soundFontFileName,
                tabs = t.tabs,
                midi = MidiUiState(midi.supported, midi.devices, midi.connectedName, midi.recording),
                projects = t.projects,
                projectsLoading = t.loading,
            )
        }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            EditorUiState(
                project = null,
                selection = emptySet(),
                prefs = EditorPrefs(),
                viewport = ViewportState(),
                viewportEpoch = 0,
                canUndo = false,
                canRedo = false,
                autosave = AutosaveState.Idle,
                boot = BootState.Loading,
                audio = emptyMap(),
                isPlaying = false,
                busy = BusyState(),
                trackPickerVisible = false,
                soundFontCustom = false,
                soundFontFileName = null,
                tabs = emptyList(),
                midi = MidiUiState(),
                projects = emptyList(),
                projectsLoading = false,
            )
        )

    init {
        // Give track 0 a voice immediately; per-track fonts are restored from
        // each project when its tab activates (restoreTrackFonts).
        audio.loadForTrack(0, Sf2Source.Bundled)
        // Register a legacy single-file font (pre-library versions stored one
        // global custom.sf2) so it stays available in the library.
        viewModelScope.launch {
            withContext(Dispatchers.IO) { registerLegacyStoredFont() }
        }
        midiInput.start()
        viewModelScope.launch {
            midiInput.events.collect { handleMidiInput(it) }
        }
        // Whenever a SoundFont finishes loading, re-apply the stored external
        // volume (or the neutral gain for the bundled piano) so the engine
        // always matches the settings slider.
        viewModelScope.launch {
            audio.statuses.collect { statuses ->
                val ready = statuses.values.any { it is TrackAudioStatus.Ready }
                if (ready) {
                    audio.setVolume(if (_soundFontCustom.value) _prefs.value.soundFontVolume else 1f)
                }
                // Assignments add/remove banks from the library; keep the
                // library list in sync with whatever the engine just did.
                refreshLibraryFonts()
            }
        }
        viewModelScope.launch { restoreWorkspace() }
        viewModelScope.launch {
            combine(_project, _prefs, _viewport) { p, pr, v -> Triple(p, pr, v) }
                .drop(1)
                .collect {
                    if (autosaveEnabled && _project.value != null) scheduleAutosave()
                }
        }
        viewModelScope.launch {
            combine(_prefs, _tabs, _activeTabIndex) { pr, tabs, active -> Triple(pr, tabs, active) }
                .drop(1)
                .collect { persistWorkspace() }
        }
    }

    // ---------------------------------------------------------------------
    // Host bridge used by the custom piano roll view
    // ---------------------------------------------------------------------

    fun project(): Project? = _project.value
    fun prefs(): EditorPrefs = _prefs.value
    fun selection(): Set<Long> = _selection.value
    /** Index of the currently edited track. */
    fun activeTrackIndex(): Int {
        val p = _project.value ?: return 0
        return p.activeTrack.coerceIn(0, p.tracks.size - 1)
    }
    fun playheadTick(): Double = playback.currentTick()
    fun isPlaying(): Boolean = playback.isPlaying.value
    fun isAudioReady(): Boolean = audio.isReady(activeTrackIndex())

    fun noteById(id: Long): Note? = _project.value?.noteById(id)

    fun selectedNotesSnapshot(): List<Note> = selectedNotes()

    fun requestNoteInspector(id: Long) {
        if (_project.value?.noteById(id) == null) return
        _selection.value = setOf(id)
        _inspectorNoteId.value = id
    }

    fun dismissNoteInspector() {
        _inspectorNoteId.value = null
    }

    fun onViewportSettled(viewport: ViewportState) {
        if (_viewport.value != viewport) _viewport.value = viewport
    }

    fun onHoverInfo(info: HoverInfo?) {
        _hover.value = info
    }

    fun previewNote(pitch: Int, velocity: Int) {
        if (!audio.isReady(activeTrackIndex())) return
        val channel = _project.value?.tracks?.getOrNull(activeTrackIndex())?.channel ?: 0
        previewJobs[pitch]?.cancel()
        audio.noteOn(activeTrackIndex(), pitch, velocity.coerceIn(1, 127), channel)
        previewJobs[pitch] = viewModelScope.launch {
            delay(320)
            audio.noteOff(activeTrackIndex(), pitch, channel)
            previewJobs.remove(pitch)
        }
    }

    fun addNoteAt(pitch: Int, startTick: Int, durationTicks: Int): Long? {
        val p = _project.value ?: return null
        val start = startTick.coerceAtLeast(0)
        val dur = durationTicks.coerceAtLeast(1)
        val id = p.nextNoteId
        val note = Note(
            id = id,
            pitch = pitch.coerceIn(0, 127),
            startTick = start,
            durationTicks = dur,
            velocity = _prefs.value.inputVelocity,
            channel = p.tracks[activeTrackIndex()].channel,
        )
        pushUndo()
        val notes = p.notes + note
        applyNotes(notes, p.copy(nextNoteId = id + 1))
        _selection.value = setOf(id)
        previewNote(note.pitch, note.velocity)
        return id
    }

    /**
     * The roll previews drags locally and calls this once when the gesture ends.
     * One undo entry is created for the whole gesture.
     */
    fun commitRollNotes(newNotes: List<Note>) {
        val p = _project.value ?: return
        if (newNotes == p.notes) return
        pushUndo()
        applyNotes(newNotes, p)
    }

    fun setRollSelection(ids: Set<Long>) {
        val available = _project.value?.notes?.mapTo(HashSet()) { it.id } ?: emptySet()
        _selection.value = ids.filterTo(LinkedHashSet()) { it in available }
    }

    fun deleteSelection() {
        val p = _project.value ?: return
        val ids = _selection.value
        if (ids.isEmpty()) {
            postMessage(app.getString(R.string.msg_select_for_delete))
            return
        }
        pushUndo()
        applyNotes(p.notes.filterNot { it.id in ids }, p)
        _selection.value = emptySet()
    }

    fun deleteNotes(ids: Set<Long>) {
        val p = _project.value ?: return
        if (ids.isEmpty()) return
        pushUndo()
        applyNotes(p.notes.filterNot { it.id in ids }, p)
        _selection.value = _selection.value - ids
    }

    /**
     * Double-tapping a note is a quick delete gesture. It is still a normal
     * undoable edit, so the snackbar points at Undo for accidental taps.
     */
    fun deleteNoteByDoubleTap(id: Long) {
        val p = _project.value ?: return
        if (p.noteById(id) == null) return
        deleteNotes(setOf(id))
        postMessage(app.getString(R.string.msg_notes_deleted))
    }

    fun selectAll() {
        _selection.value = _project.value?.notes?.mapTo(LinkedHashSet()) { it.id } ?: emptySet()
    }

    fun clearSelection() {
        _selection.value = emptySet()
    }

    fun toggleSelection(id: Long) {
        val current = _selection.value
        _selection.value = if (id in current) current - id else current + id
    }

    fun copySelection() {
        val selected = selectedNotes()
        if (selected.isEmpty()) {
            postMessage(app.getString(R.string.msg_select_for_copy))
            return
        }
        clipboardBaseTick = selected.minOf { it.startTick }
        clipboard = selected.map { it.copy(startTick = it.startTick - clipboardBaseTick) }
        postMessage(app.getString(R.string.msg_copied, clipboard.size))
    }

    fun cutSelection() {
        if (_selection.value.isEmpty()) return
        copySelection()
        deleteSelection()
    }

    fun pasteAtPlayhead() {
        val p = _project.value ?: return
        if (clipboard.isEmpty()) {
            postMessage(app.getString(R.string.msg_clipboard_empty))
            return
        }
        val at = snapIfNeeded(playback.currentTick().toInt().coerceAtLeast(0))
        var nextId = p.nextNoteId
        val pasted = clipboard.map { n ->
            n.copy(
                id = nextId++,
                startTick = (at + n.startTick).coerceAtLeast(0),
                channel = p.tracks[activeTrackIndex()].channel,
            )
        }
        pushUndo()
        applyNotes(p.notes + pasted, p.copy(nextNoteId = nextId))
        _selection.value = pasted.mapTo(LinkedHashSet()) { it.id }
        previewNote(pasted.first().pitch, pasted.first().velocity)
    }

    fun duplicateSelection() {
        val p = _project.value ?: return
        val selected = selectedNotes()
        if (selected.isEmpty()) {
            postMessage(app.getString(R.string.msg_select_for_duplicate))
            return
        }
        val step = duplicateStepTicks(p)
        var nextId = p.nextNoteId
        val copies = selected.map { n ->
            n.copy(id = nextId++, startTick = n.startTick + step)
        }
        pushUndo()
        applyNotes(p.notes + copies, p.copy(nextNoteId = nextId))
        _selection.value = copies.mapTo(LinkedHashSet()) { it.id }
        previewNote(copies.first().pitch, copies.first().velocity)
    }

    fun duplicateNote(id: Long) {
        val p = _project.value ?: return
        val note = p.noteById(id) ?: return
        val copy = note.copy(id = p.nextNoteId, startTick = note.startTick + duplicateStepTicks(p))
        pushUndo()
        applyNotes(p.notes + copy, p.copy(nextNoteId = p.nextNoteId + 1))
        _selection.value = setOf(copy.id)
        previewNote(copy.pitch, copy.velocity)
    }

    fun transposeSelection(semitones: Int) {
        val p = _project.value ?: return
        val selected = selectedNotes()
        if (selected.isEmpty()) {
            postMessage(app.getString(R.string.msg_select_for_transpose))
            return
        }
        val ids = selected.mapTo(HashSet()) { it.id }
        var changed = false
        val notes = p.notes.map { n ->
            if (n.id in ids) {
                val pitch = (n.pitch + semitones).coerceIn(0, 127)
                if (pitch != n.pitch) changed = true
                n.copy(pitch = pitch)
            } else n
        }
        if (!changed) return
        pushUndo()
        applyNotes(notes, p)
        selected.firstOrNull()?.let { previewNote((it.pitch + semitones).coerceIn(0, 127), it.velocity) }
    }

    fun adjustSelectionLength(deltaTicks: Int) {
        val p = _project.value ?: return
        val selected = selectedNotes()
        if (selected.isEmpty()) return
        val ids = selected.mapTo(HashSet()) { it.id }
        val notes = p.notes.map { n ->
            if (n.id in ids) n.copy(durationTicks = (n.durationTicks + deltaTicks).coerceAtLeast(1)) else n
        }
        pushUndo()
        applyNotes(notes, p)
    }

    fun setSelectionDuration(durationTicks: Int) {
        val p = _project.value ?: return
        val selected = selectedNotes()
        if (selected.isEmpty()) return
        val ids = selected.mapTo(HashSet()) { it.id }
        val dur = durationTicks.coerceAtLeast(1)
        pushUndo()
        applyNotes(p.notes.map { if (it.id in ids) it.copy(durationTicks = dur) else it }, p)
    }

    fun setSelectionVelocity(velocity: Int) {
        val p = _project.value ?: return
        val selected = selectedNotes()
        if (selected.isEmpty()) return
        val ids = selected.mapTo(HashSet()) { it.id }
        val v = velocity.coerceIn(1, 127)
        pushUndo()
        applyNotes(p.notes.map { if (it.id in ids) it.copy(velocity = v) else it }, p)
        previewNote(selected.first().pitch, v)
    }

    fun updateNote(
        id: Long,
        pitch: Int? = null,
        startTick: Int? = null,
        durationTicks: Int? = null,
        velocity: Int? = null,
    ) {
        val p = _project.value ?: return
        val note = p.noteById(id) ?: return
        val updated = note.copy(
            pitch = (pitch ?: note.pitch).coerceIn(0, 127),
            startTick = (startTick ?: note.startTick).coerceAtLeast(0),
            durationTicks = (durationTicks ?: note.durationTicks).coerceAtLeast(1),
            velocity = (velocity ?: note.velocity).coerceIn(1, 127),
        )
        if (updated == note) return
        pushUndo()
        applyNotes(p.notes.map { if (it.id == id) updated else it }, p)
        previewNote(updated.pitch, updated.velocity)
    }

    fun nudgeNote(noteId: Long, deltaTicks: Int, deltaPitch: Int) {
        val p = _project.value ?: return
        val note = p.noteById(noteId) ?: return
        val moved = note.shifted(deltaTicks, deltaPitch).clampInsideSong()
        pushUndo()
        applyNotes(p.notes.map { if (it.id == noteId) moved else it }, p)
    }

    fun resizeNoteBy(noteId: Long, deltaTicks: Int) {
        val p = _project.value ?: return
        val note = p.noteById(noteId) ?: return
        val resized = note.copy(durationTicks = (note.durationTicks + deltaTicks).coerceAtLeast(1))
        if (resized == note) return
        pushUndo()
        applyNotes(p.notes.map { if (it.id == noteId) resized else it }, p)
    }

    fun quantizeSelection() {
        val ids = _selection.value
        if (ids.isEmpty()) {
            postMessage(app.getString(R.string.msg_select_for_quantize))
            return
        }
        quantize(ids)
    }

    fun quantizeAll() {
        quantize(_project.value?.notes?.mapTo(HashSet()) { it.id } ?: emptySet())
    }

    private fun quantize(ids: Set<Long>) {
        val p = _project.value ?: return
        if (ids.isEmpty()) return
        val grid = _prefs.value.grid
        if (grid == GridUnit.OFF) {
            postMessage(app.getString(R.string.msg_snap_needed))
            return
        }
        val notes = p.notes.map { n ->
            if (n.id in ids) {
                val start = snapTick(n.startTick, grid, p.ppq).coerceAtLeast(0)
                n.copy(startTick = start)
            } else n
        }
        pushUndo()
        applyNotes(notes, p)
        postMessage(app.getString(R.string.msg_quantized, ids.size))
    }

    fun setBpm(bpm: Double) {
        val p = _project.value ?: return
        val value = bpm.coerceIn(20.0, 400.0)
        if (abs(p.bpm - value) < 0.0001) return
        pushUndo()
        _project.value = p.copy(bpm = value)
        playback.setProject(_project.value!!)
    }

    // -----------------------------------------------------------------
    // Tempo editor (project-wide tempo map)
    // -----------------------------------------------------------------

    /** Adds or replaces a tempo change at [tick] (tick > 0). */
    fun setTempoPoint(tick: Int, bpm: Double) {
        val p = _project.value ?: return
        if (tick <= 0) return
        commitTempoChanges(
            p,
            p.tempoChanges.filter { it.tick != tick } +
                TempoPoint(tick, bpm.coerceIn(20.0, 400.0)),
        )
    }

    /** Removes the tempo change at [tick]. */
    fun removeTempoPoint(tick: Int) {
        val p = _project.value ?: return
        if (tick <= 0) return
        if (p.tempoChanges.none { it.tick == tick }) return
        commitTempoChanges(p, p.tempoChanges.filter { it.tick != tick })
    }

    /** Moves a tempo change from [fromTick] to [toTick] with a new [bpm]. */
    fun moveTempoPoint(fromTick: Int, toTick: Int, bpm: Double) {
        val p = _project.value ?: return
        if (fromTick <= 0 || toTick <= 0) return
        if (fromTick == toTick) {
            setTempoPoint(toTick, bpm)
            return
        }
        // Keep the moved point's ramp flag.
        val ramp = p.tempoChanges.firstOrNull { it.tick == fromTick }?.ramp ?: false
        commitTempoChanges(
            p,
            p.tempoChanges.filter { it.tick != fromTick && it.tick != toTick } +
                TempoPoint(toTick, bpm.coerceIn(20.0, 400.0), ramp),
        )
    }

    /** Toggles a tempo change between step (jump) and linear ramp. */
    fun toggleTempoRamp(tick: Int) {
        val p = _project.value ?: return
        if (tick <= 0) return
        val idx = p.tempoChanges.indexOfFirst { it.tick == tick }
        if (idx < 0) return
        val target = p.tempoChanges[idx]
        commitTempoChanges(
            p,
            p.tempoChanges.toMutableList().also { it[idx] = target.copy(ramp = !target.ramp) },
        )
        postMessage(
            if (!target.ramp) app.getString(R.string.msg_tempo_ramp_on)
            else app.getString(R.string.msg_tempo_ramp_off)
        )
    }

    private fun commitTempoChanges(p: Project, changes: List<TempoPoint>) {
        pushUndo()
        _project.value = p.copy(tempoChanges = changes.sortedBy { it.tick })
        playback.setProject(_project.value!!)
    }

    fun setTimeSignature(numerator: Int, denominator: Int) {
        val p = _project.value ?: return
        val sig = runCatching { TimeSignature(numerator, denominator) }.getOrNull() ?: return
        if (p.timeSignature == sig) return
        pushUndo()
        val sigs = p.timeSignatures.toMutableList()
        val idx = sigs.indexOfFirst { it.tick == 0 }
        val point = TimeSignaturePoint(0, sig)
        if (idx >= 0) sigs[idx] = point else sigs.add(0, point)
        val updated = p.copy(
            timeSignature = sig,
            timeSignatures = sigs.sortedBy { it.tick },
        )
        _project.value = updated
        playback.setProject(updated)
    }

    fun toggleLoop() {
        val p = _project.value ?: return
        if (!p.loopEnabled && p.loopEndTick <= p.loopStartTick) {
            val end = p.loopStartTick + p.ppq * 16
            _project.value = p.copy(loopEnabled = true, loopEndTick = end)
        } else {
            _project.value = p.copy(loopEnabled = !p.loopEnabled)
        }
        playback.setProject(_project.value!!)
    }

    fun setLoopRange(startTick: Int, endTick: Int) {
        val p = _project.value ?: return
        val a = min(startTick, endTick).coerceAtLeast(0)
        val b = max(startTick, endTick).coerceAtLeast(a + 1)
        _project.value = p.copy(loopStartTick = a, loopEndTick = b, loopEnabled = true)
        playback.setProject(_project.value!!)
    }

    fun loopFromSelection() {
        val selected = selectedNotes()
        if (selected.isEmpty()) {
            postMessage(app.getString(R.string.msg_select_for_loop))
            return
        }
        val p = _project.value ?: return
        val start = snapIfNeeded(selected.minOf { it.startTick }.coerceAtLeast(0))
        val end = snapIfNeeded(selected.maxOf { it.endTick }.coerceAtLeast(start + 1))
        _project.value = p.copy(loopStartTick = start, loopEndTick = end, loopEnabled = true)
        playback.setProject(_project.value!!)
        postMessage(app.getString(R.string.msg_loop_set))
    }

    fun play() {
        val p = _project.value ?: return
        val ti = activeTrackIndex()
        when (val status = audio.statuses.value.getOrDefault(ti, TrackAudioStatus.Loading)) {
            is TrackAudioStatus.Loading -> {
                postMessage(app.getString(R.string.msg_piano_loading))
                return
            }
            is TrackAudioStatus.Failed -> {
                postMessage(app.getString(R.string.msg_sound_error, status.message))
                return
            }
            is TrackAudioStatus.Ready -> Unit
        }
        playback.play(p)
    }

    fun pause() = playback.pause()

    fun stopPlayback() {
        playback.stop()
    }

    fun togglePlayback() {
        if (playback.isPlaying.value) pause() else play()
    }

    fun seekTo(tick: Double) {
        playback.seek(tick)
        // The stopped-transport recording cursor restarts from the new
        // position, so punching in mid-song records from there.
        if (_midiRecording.value) {
            midiArmMillis = SystemClock.uptimeMillis()
            midiArmStartTick = tick
        }
    }

    fun setGrid(grid: GridUnit) {
        _prefs.value = _prefs.value.copy(grid = grid)
    }

    fun setInputDuration(duration: GridUnit) {
        _prefs.value = _prefs.value.copy(inputDuration = duration)
    }

    fun cycleInputDuration() {
        val values = GridUnit.entries.filter { it != GridUnit.OFF }
        val idx = values.indexOf(_prefs.value.inputDuration)
        _prefs.value = _prefs.value.copy(inputDuration = values[(idx + 1) % values.size])
    }

    fun cycleGrid() {
        val values = GridUnit.entries
        val idx = values.indexOf(_prefs.value.grid)
        _prefs.value = _prefs.value.copy(grid = values[(idx + 1) % values.size])
    }

    fun setSnapEnabled(on: Boolean) {
        _prefs.value = _prefs.value.copy(snapEnabled = on)
    }

    fun setAutoScroll(on: Boolean) {
        _prefs.value = _prefs.value.copy(autoScroll = on)
    }

    fun setFingerEditing(on: Boolean) {
        _prefs.value = _prefs.value.copy(fingerEditing = on)
    }

    fun setInputVelocity(velocity: Int) {
        _prefs.value = _prefs.value.copy(inputVelocity = velocity.coerceIn(1, 127))
    }

    /**
     * Volume of the loaded external SoundFont, exposed by the settings
     * slider. Applies immediately to the running synth and, through the
     * export path, to MP3/AAC rendering.
     */
    fun setSoundFontVolume(value: Float) {
        val clamped = value.coerceIn(0f, 2f)
        _prefs.value = _prefs.value.copy(soundFontVolume = clamped)
        if (_soundFontCustom.value) audio.setVolume(clamped)
    }

    fun setShowSustainLane(on: Boolean) {
        _prefs.value = _prefs.value.copy(showSustainLane = on)
    }

    /** Shows/hides the velocity graph overlaid on the piano roll. */
    fun toggleVelocityEditor() {
        _prefs.value = _prefs.value.copy(velocityEditor = !_prefs.value.velocityEditor)
    }

    /** Shows/hides the sustain pedal lane under the piano roll. */
    fun toggleSustainLane() {
        _prefs.value = _prefs.value.copy(showSustainLane = !_prefs.value.showSustainLane)
    }

    /** Shows/hides the tempo editor lane under the piano roll. */
    fun toggleTempoLane() {
        _prefs.value = _prefs.value.copy(showTempoLane = !_prefs.value.showTempoLane)
    }

    /**
     * Shows/hides the other tracks' notes as grayed-out ghosts behind the
     * edited track. Only the active track's notes can be selected or edited;
     * ghost notes are display-only.
     */
    fun toggleGhostNotes() {
        _prefs.value = _prefs.value.copy(showGhostNotes = !_prefs.value.showGhostNotes)
    }

    /**
     * Turns the touch selection tool on/off. While on, drags sweep a marquee
     * and taps add to (or remove from) the current selection.
     */
    fun toggleMultiSelectMode() {
        _prefs.value = _prefs.value.copy(multiSelectMode = !_prefs.value.multiSelectMode)
    }

    fun setMultiSelectMode(on: Boolean) {
        if (_prefs.value.multiSelectMode != on) {
            _prefs.value = _prefs.value.copy(multiSelectMode = on)
        }
    }

    fun toggleFingerEditing() {
        _prefs.value = _prefs.value.copy(fingerEditing = !_prefs.value.fingerEditing)
    }

    fun undo() {
        val p = _project.value ?: return
        val snapshot = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(snapshotOf(p))
        restoreSnapshot(snapshot)
        updateHistoryCounts()
        postMessage(app.getString(R.string.msg_undo))
    }

    fun redo() {
        val p = _project.value ?: return
        val snapshot = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(snapshotOf(p))
        restoreSnapshot(snapshot)
        updateHistoryCounts()
        postMessage(app.getString(R.string.msg_redo))
    }

    // ---------------------------------------------------------------------
    // Tracks and project lifecycle
    // ---------------------------------------------------------------------

    fun selectTrack(index: Int) {
        val p = _project.value ?: return
        if (index !in p.tracks.indices || index == p.activeTrack) {
            _trackPickerVisible.value = false
            return
        }
        undoStack.clear()
        redoStack.clear()
        updateHistoryCounts()
        _selection.value = emptySet()
        val updated = p.copy(activeTrack = index)
        _project.value = updated
        playback.setProject(updated)
        _trackPickerVisible.value = false
        postMessage(app.getString(R.string.msg_track_editing, p.tracks[index].name))
    }

    /** Adds a new empty track and makes it active. */
    fun addTrack() {
        val p = _project.value ?: return
        val newTrack = Track(
            name = "Track ${p.tracks.size + 1}",
            channel = p.tracks.size % 16,
            notes = emptyList(),
            rawEvents = emptyList(),
            isDrum = false,
            soundFontPath = "",
            presetIndex = 0,
        )
        val updated = p.copy(tracks = p.tracks + newTrack, activeTrack = p.tracks.size)
        _project.value = updated
        playback.setProject(updated)
        postMessage(app.getString(R.string.msg_track_added, newTrack.name))
    }

    /** Removes the given track (must be more than 1 track). */
    fun removeTrack(index: Int) {
        val p = _project.value ?: return
        if (p.tracks.size <= 1 || index !in p.tracks.indices) return
        val newTracks = p.tracks.filterIndexed { i, _ -> i != index }
        val newActive = p.activeTrack.coerceIn(0, newTracks.size - 1)
        val updated = p.copy(tracks = newTracks, activeTrack = newActive)
        _project.value = updated
        playback.setProject(updated)
        postMessage(app.getString(R.string.msg_track_deleted, p.tracks[index].name))
    }

    /** Toggles the mute state of the given track. */
    fun toggleTrackMute(index: Int) {
        val p = _project.value ?: return
        if (index !in p.tracks.indices) return
        val t = p.tracks[index]
        val newTracks = p.tracks.toMutableList().also { it[index] = t.copy(isMuted = !t.isMuted) }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
        postMessage(if (!t.isMuted) app.getString(R.string.msg_muted, t.name) else app.getString(R.string.msg_unmuted, t.name))
    }

    /** Toggles the solo state of the given track. */
    fun toggleTrackSolo(index: Int) {
        val p = _project.value ?: return
        if (index !in p.tracks.indices) return
        val t = p.tracks[index]
        val newTracks = p.tracks.toMutableList().also { it[index] = t.copy(isSolo = !t.isSolo) }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
        postMessage(if (!t.isSolo) app.getString(R.string.msg_soloed, t.name) else app.getString(R.string.msg_unsoloed, t.name))
    }

    /** Toggles the track list panel visibility. */
    fun toggleTrackPanel() {
        _trackPanelVisible.value = !_trackPanelVisible.value
    }

    /** Renames the given track and persists the change. */
    fun renameTrack(index: Int, name: String) {
        val p = _project.value ?: return
        if (index !in p.tracks.indices) return
        val trimmed = name.trim().take(40).ifBlank { p.tracks[index].name }
        if (trimmed == p.tracks[index].name) return
        val newTracks = p.tracks.toMutableList().also {
            it[index] = p.tracks[index].copy(name = trimmed)
        }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
        postMessage(app.getString(R.string.msg_track_renamed, trimmed))
    }

    // -----------------------------------------------------------------
    // Sustain pedal (CC64) editing from the piano-roll lane
    // -----------------------------------------------------------------

    /** Adds a sustain pedal segment (CC64 down at start, up at end). */
    fun addSustainSegment(trackIndex: Int, startTick: Int, endTick: Int) {
        val p = _project.value ?: return
        if (trackIndex !in p.tracks.indices) return
        val lo = min(startTick, endTick).coerceAtLeast(0)
        val hi = max(startTick, endTick)
        if (hi - lo < 1) return
        val t = p.tracks[trackIndex]
        val down = RawEvent(lo, 0xB0, intArrayOf(64, 127))
        val up = RawEvent(hi, 0xB0, intArrayOf(64, 0))
        val newEvents = (t.rawEvents + down + up).sortedBy { it.tick }
        commitTrackEvents(trackIndex, newEvents)
    }

    /** Removes the sustain segment whose pedal-down event sits at [downTick]. */
    fun removeSustainSegment(trackIndex: Int, downTick: Int) {
        val p = _project.value ?: return
        val t = p.tracks.getOrNull(trackIndex) ?: return
        val down = t.rawEvents.firstOrNull {
            it.isSustain && it.tick == downTick && it.data[1] >= 64
        } ?: return
        val up = t.rawEvents.firstOrNull {
            it !== down && it.isSustain && it.tick >= downTick && it.data[1] < 64
        }
        val newEvents = t.rawEvents.toMutableList().also {
            it.remove(down)
            if (up != null) it.remove(up)
        }
        commitTrackEvents(trackIndex, newEvents)
    }

    private fun commitTrackEvents(trackIndex: Int, events: List<RawEvent>) {
        val p = _project.value ?: return
        if (trackIndex !in p.tracks.indices) return
        val newTracks = p.tracks.toMutableList().also {
            it[trackIndex] = p.tracks[trackIndex].copy(rawEvents = events)
        }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
    }

    /** Opens the per-track audio export flow (SAF picker handled by the host). */
    fun requestTrackExport(trackIndex: Int, format: AudioExportFormat) {
        if (_project.value?.tracks?.getOrNull(trackIndex)?.notes.isNullOrEmpty()) {
            postMessage(app.getString(R.string.msg_export_no_notes))
            return
        }
        _uiCommands.tryEmit(UiCommand.ExportTrackAudio(trackIndex, format))
    }

    /** Opens the per-track MIDI export flow (SAF picker handled by the host). */
    fun requestTrackMidiExport(trackIndex: Int) {
        if (_project.value?.tracks?.getOrNull(trackIndex)?.notes.isNullOrEmpty()) {
            postMessage(app.getString(R.string.msg_export_no_notes_midi))
            return
        }
        _uiCommands.tryEmit(UiCommand.ExportTrackMidi(trackIndex))
    }

    /** Exports only the given track as a MIDI file. */
    fun exportTrackMidi(uri: Uri, trackIndex: Int) {
        val p = _project.value ?: return
        if (_busy.value.exporting) return
        if (trackIndex !in p.tracks.indices || p.tracks[trackIndex].notes.isEmpty()) {
            postMessage(app.getString(R.string.msg_export_no_notes_midi))
            return
        }
        _busy.value = _busy.value.copy(exporting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // Serialize a project view that contains only this track.
                    val single = p.copy(tracks = listOf(p.tracks[trackIndex]), activeTrack = 0)
                    val bytes = MidiFile.write(single)
                    app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: throw IOException(app.getString(R.string.msg_save_open_failed))
                }
            }
            result.fold(
                onSuccess = { postMessage(app.getString(R.string.msg_track_exported_midi, p.tracks[trackIndex].name)) },
                onFailure = { t -> postMessage(app.getString(R.string.msg_export_failed, t.message ?: t.javaClass.simpleName)) }
            )
            _busy.value = _busy.value.copy(exporting = false)
        }
    }

    /** Exports only the given track as MP3/AAC. */
    fun exportTrackAudio(uri: Uri, format: AudioExportFormat, trackIndex: Int) {
        val p = _project.value ?: return
        if (_busy.value.exporting) return
        if (trackIndex !in p.tracks.indices || p.tracks[trackIndex].notes.isEmpty()) {
            postMessage(app.getString(R.string.msg_export_no_notes))
            return
        }
        playback.pause()
        _busy.value = _busy.value.copy(exporting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val font = audio.soundFontFor(trackIndex)
                        ?: throw IOException(app.getString(R.string.msg_sound_not_ready))
                    val single = p.copy(tracks = listOf(p.tracks[trackIndex]), activeTrack = 0)
                    val pcm = AudioExporter.renderPcm(single, font, audio.currentUserVolume())
                    if (pcm.isEmpty()) throw IOException(app.getString(R.string.msg_export_empty_audio))
                    when (format) {
                        AudioExportFormat.MP3 ->
                            app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                                AudioExporter.encodeMp3(pcm, out)
                            } ?: throw IOException(app.getString(R.string.msg_save_open_failed))
                        AudioExportFormat.AAC ->
                            app.contentResolver.openFileDescriptor(uri, "rwt")?.use { fd ->
                                AudioExporter.encodeAac(pcm, fd.fileDescriptor)
                            } ?: throw IOException(app.getString(R.string.msg_save_open_failed))
                    }
                }
            }
            result.fold(
                onSuccess = { postMessage(app.getString(R.string.msg_track_exported, p.tracks[trackIndex].name, format.label)) },
                onFailure = { t -> postMessage(app.getString(R.string.msg_export_failed, t.message ?: t.javaClass.simpleName)) }
            )
            _busy.value = _busy.value.copy(exporting = false)
        }
    }

    /** Presets of the given track, empty when no SoundFont is loaded. */
    fun trackPresets(trackIndex: Int): List<SoundFontPreset> {
        return audio.soundFontFor(trackIndex)?.presets ?: emptyList()
    }

    /** SoundFonts of the app-wide global library (parsed banks, shared). */
    fun libraryFonts(): List<LibraryFont> = audio.libraryFonts()

    /** The source assigned to the given track, null when not loaded yet. */
    fun trackFontSource(trackIndex: Int): Sf2Source? = audio.trackSource(trackIndex)

    /**
     * Assigns a library source (bundled piano or a library file) to a track
     * and persists the choice in the project.
     */
    fun assignTrackFont(trackIndex: Int, source: Sf2Source) {
        val p = _project.value ?: return
        if (trackIndex !in p.tracks.indices) return
        val track = p.tracks[trackIndex]
        if (source is Sf2Source.File && !java.io.File(source.path).isFile) {
            postMessage(app.getString(R.string.msg_font_not_found))
            return
        }
        val newPath = when (source) {
            Sf2Source.Bundled -> ""
            is Sf2Source.File -> source.path
        }
        val newTracks = p.tracks.toMutableList().also {
            it[trackIndex] = track.copy(soundFontPath = newPath)
        }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
        audio.loadForTrack(trackIndex, source, track.presetIndex)
        refreshLibraryFonts()
        if (trackIndex == activeTrackIndex()) syncSoundFontUiState()
        postMessage(app.getString(R.string.msg_sound_assigned, track.name, Sf2Source.displayName(source, app)))
    }

    /** Removes a file font from the global library; its tracks fall back to bundled. */
    fun removeLibraryFont(key: String) {
        if (key == Sf2Source.BUNDLED_KEY) return
        val affected = audio.removeFont(key)
        val p = _project.value ?: return
        refreshLibraryFonts()
        if (affected.isEmpty()) {
            postMessage(app.getString(R.string.msg_library_removed))
            return
        }
        val newTracks = p.tracks.mapIndexed { i, t ->
            if (i in affected) t.copy(soundFontPath = "") else t
        }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
        syncSoundFontUiState()
        refreshLibraryFonts()
        postMessage(app.getString(R.string.msg_library_removed_fallback))
    }

    /**
     * Switches the SoundFont preset (instrument) of the given track. The
     * choice is stored on the track so it survives restarts and re-applies
     * whenever the track's font loads.
     */
    fun setTrackPreset(trackIndex: Int, presetIndex: Int) {
        val p = _project.value ?: return
        if (trackIndex !in p.tracks.indices) return
        val track = p.tracks[trackIndex]
        val newTracks = p.tracks.toMutableList().also {
            it[trackIndex] = track.copy(presetIndex = presetIndex)
        }
        val updated = p.copy(tracks = newTracks)
        _project.value = updated
        playback.setProject(updated)
        audio.selectPreset(trackIndex, presetIndex)
        val name = audio.soundFontFor(trackIndex)?.presets?.getOrNull(presetIndex)?.name
        postMessage(
            if (name != null) app.getString(R.string.msg_preset_name, name)
            else app.getString(R.string.msg_preset_n, presetIndex + 1)
        )
    }

    /**
     * Restores every track's assigned font and preset when a project becomes
     * active. Banks are shared in the engine's library, so fonts already in
     * memory are not re-parsed. Files that vanished fall back to the bundled
     * piano and the stale path is cleared.
     */
    private fun restoreTrackFonts(p: Project) {
        viewModelScope.launch {
            p.tracks.forEachIndexed { index, track ->
                val source = when {
                    track.soundFontPath.isBlank() -> Sf2Source.Bundled
                    java.io.File(track.soundFontPath).isFile -> Sf2Source.File(track.soundFontPath)
                    else -> {
                        // Stored file is gone (uninstalled cleanup etc.).
                        val fixed = p.tracks
                            .toMutableList()
                            .also { it[index] = track.copy(soundFontPath = "") }
                        _project.value = p.copy(tracks = fixed)
                        Sf2Source.Bundled
                    }
                }
                audio.loadForTrack(index, source, track.presetIndex)
            }
            syncSoundFontUiState()
        }
    }

    /** Mirrors the active track's font into the settings dialog state. */
    private fun syncSoundFontUiState() {
        when (val source = audio.trackSource(activeTrackIndex())) {
            is Sf2Source.File -> {
                _soundFontCustom.value = true
                _soundFontFileName.value = java.io.File(source.path).name
            }
            else -> {
                _soundFontCustom.value = false
                _soundFontFileName.value = null
            }
        }
    }

    fun dismissTrackPicker() {
        _trackPickerVisible.value = false
    }

    fun openTrackPicker() {
        val p = _project.value ?: return
        if (p.tracks.size > 1) _trackPickerVisible.value = true
    }

    fun newProject() {
        val id = ProjectRepository.newId()
        val project = Project.empty()
        openTab(TabState(id, project, emptySet(), ViewportState(), emptyList(), emptyList(), emptyList(), 0))
        saveNow()
        postMessage(app.getString(R.string.msg_new_project))
    }

    fun renameProject(title: String) {
        val p = _project.value ?: return
        val clean = title.trim().take(80).ifBlank { app.getString(R.string.msg_saved_title) }
        if (clean == p.title) return
        _project.value = p.copy(title = clean)
        scheduleAutosave()
    }

    // ---------------------------------------------------------------------
    // Tabs
    // ---------------------------------------------------------------------

    /** Snapshot of the currently live tab. */
    private fun captureActiveTab(): TabState? {
        val project = _project.value ?: return null
        val id = _tabs.value.getOrNull(_activeTabIndex.value)?.id ?: return null
        return TabState(
            id = id,
            project = project,
            selection = _selection.value,
            viewport = _viewport.value,
            undo = undoStack.toList(),
            redo = redoStack.toList(),
            clipboard = clipboard,
            clipboardBaseTick = clipboardBaseTick,
        )
    }

    /** Stores the live editor state back into the tab list. */
    private fun commitActiveTab() {
        val index = _activeTabIndex.value
        val snapshot = captureActiveTab() ?: return
        val tabs = _tabs.value.toMutableList()
        if (index in tabs.indices) {
            tabs[index] = snapshot
            _tabs.value = tabs
        }
    }

    private fun openTab(tab: TabState) {
        commitActiveTab()
        val tabs = _tabs.value + tab
        _tabs.value = tabs
        activateTab(tabs.lastIndex)
    }

    fun switchTab(index: Int) {
        if (index == _activeTabIndex.value) return
        commitActiveTab()
        val outgoing = _tabs.value.getOrNull(_activeTabIndex.value)
        if (outgoing != null) persistTab(outgoing)
        activateTab(index)
    }

    fun closeTab(index: Int) {
        val tabs = _tabs.value.toMutableList()
        if (index !in tabs.indices) return
        val closingActive = index == _activeTabIndex.value
        // Capture the active tab first so a non-active close cannot persist a
        // stale copy over edits that autosave has already written.
        val liveSnapshot = captureActiveTab()
        val closing = if (closingActive && liveSnapshot != null) liveSnapshot else tabs[index]
        tabs.removeAt(index)
        _tabs.value = tabs
        viewModelScope.launch { persistTabNow(closing) }

        if (tabs.isEmpty()) {
            playback.stop()
            audio.allNotesOffAll()
            undoStack.clear()
            redoStack.clear()
            updateHistoryCounts()
            clipboard = emptyList()
            _selection.value = emptySet()
            _hover.value = null
            _inspectorNoteId.value = null
            _project.value = null
            _trackPickerVisible.value = false
            _activeTabIndex.value = 0
            return
        }
        if (closingActive) {
            activateTab(index.coerceAtMost(tabs.lastIndex))
        } else {
            val adjusted = if (_activeTabIndex.value > index) _activeTabIndex.value - 1 else _activeTabIndex.value
            _activeTabIndex.value = adjusted
        }
    }

    fun closeActiveTab() = closeTab(_activeTabIndex.value)

    private fun activateTab(index: Int) {
        val tabs = _tabs.value
        if (index !in tabs.indices) return
        val tab = tabs[index]
        playback.stop()
        audio.allNotesOffAll()
        _hover.value = null
        _inspectorNoteId.value = null
        _activeTabIndex.value = index
        _project.value = tab.project
        _selection.value = tab.selection
        _viewport.value = tab.viewport
        _viewportEpoch.value++
        undoStack.clear()
        undoStack.addAll(tab.undo)
        redoStack.clear()
        redoStack.addAll(tab.redo)
        clipboard = tab.clipboard
        clipboardBaseTick = tab.clipboardBaseTick
        updateHistoryCounts()
        playback.setProject(tab.project)
        autosaveEnabled = true
        _autosave.value = AutosaveState.Idle
        // Re-arm each track's assigned SoundFont and preset for this project.
        restoreTrackFonts(tab.project)
    }

    // ---------------------------------------------------------------------
    // Project browser
    // ---------------------------------------------------------------------

    fun refreshProjects() {
        _projectsLoading.value = true
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { ProjectRepository.list(app) }
            _projectList.value = list
            _projectsLoading.value = false
        }
    }

    fun openProject(id: String) {
        val existing = _tabs.value.indexOfFirst { it.id == id }
        if (existing >= 0) {
            switchTab(existing)
            return
        }
        viewModelScope.launch {
            val data = withContext(Dispatchers.IO) { ProjectRepository.load(app, id) }
                .getOrNull() ?: run {
                    postMessage(app.getString(R.string.msg_project_open_failed))
                    return@launch
                }
            openTab(
                TabState(
                    id = id,
                    project = data.project,
                    selection = emptySet(),
                    viewport = data.viewport,
                    undo = emptyList(),
                    redo = emptyList(),
                    clipboard = emptyList(),
                    clipboardBaseTick = 0,
                )
            )
            _trackPickerVisible.value = data.project.tracks.size > 1
            postMessage(app.getString(R.string.msg_project_opened, data.project.title))
        }
    }

    fun renameStoredProject(id: String, title: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { ProjectRepository.rename(app, id, title) }
            result.fold(
                onSuccess = {
                    val clean = title.trim().take(80).ifBlank { app.getString(R.string.msg_saved_title) }
                    if (_tabs.value.getOrNull(_activeTabIndex.value)?.id == id) {
                        _project.value = _project.value?.copy(title = clean)
                    }
                    refreshProjects()
                    postMessage(app.getString(R.string.msg_renamed))
                },
                onFailure = { postMessage(app.getString(R.string.msg_rename_failed)) },
            )
        }
    }

    fun deleteStoredProject(id: String) {
        val openIndex = _tabs.value.indexOfFirst { it.id == id }
        if (openIndex >= 0) closeTab(openIndex)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { ProjectRepository.delete(app, id) }
            refreshProjects()
            postMessage(app.getString(R.string.msg_project_deleted))
        }
    }

    fun suggestedFileName(): String {
        val title = _project.value?.title ?: "piano"
        val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "piano" }
        return "$safe.mid"
    }

    fun suggestedAudioFileName(format: AudioExportFormat): String {
        val title = _project.value?.title ?: "piano"
        val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "piano" }
        return "$safe.${format.extension}"
    }

    /** Suggested file name when exporting a single track. */
    fun suggestedTrackAudioFileName(trackIndex: Int, format: AudioExportFormat): String {
        val p = _project.value
        val trackName = p?.tracks?.getOrNull(trackIndex)?.name ?: "track"
        val safe = trackName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "track" }
        return "$safe.${format.extension}"
    }

    /** Suggested file name when exporting a single track as MIDI. */
    fun suggestedTrackMidiFileName(trackIndex: Int): String {
        val p = _project.value
        val trackName = p?.tracks?.getOrNull(trackIndex)?.name ?: "track"
        val safe = trackName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "track" }
        return "$safe.mid"
    }

    fun importMidi(uri: Uri) {
        if (_boot.value is BootState.Loading) {
            pendingImport = uri
            return
        }
        if (_busy.value.importing) return
        _busy.value = _busy.value.copy(importing = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = app.contentResolver
                    val meta = queryMeta(resolver, uri)
                    val knownSize = meta.second
                    if (knownSize != null && knownSize > 32L * 1024 * 1024) {
                        throw IOException(app.getString(R.string.msg_midi_too_large))
                    }
                    val bytes = resolver.openInputStream(uri)?.use { readLimited(it, 32 * 1024 * 1024) }
                        ?: throw IOException(app.getString(R.string.msg_file_open_failed))
                    val display = meta.first ?: "import.mid"
                    val title = display.substringBeforeLast('.').ifBlank { app.getString(R.string.msg_imported_song_title) }
                    MidiFile.parse(bytes, title)
                }
            }
            result.fold(
                onSuccess = { parsed ->
                    val project = parsed.project
                    val notes = project.track.notes
                    val lowest = if (notes.isEmpty()) 36f else {
                        (notes.minOf { it.pitch } - 4).toFloat().coerceIn(0f, 108f)
                    }
                    openTab(
                        TabState(
                            id = ProjectRepository.newId(),
                            project = project,
                            selection = emptySet(),
                            viewport = ViewportState(startTick = 0.0, lowestPitch = lowest),
                            undo = emptyList(),
                            redo = emptyList(),
                            clipboard = emptyList(),
                            clipboardBaseTick = 0,
                        )
                    )
                    _trackPickerVisible.value = project.tracks.size > 1
                    saveNow()
                    val warn = parsed.warnings.take(3).joinToString(" / ")
                    postMessage(
                        if (warn.isBlank()) app.getString(R.string.msg_imported, project.tracks.size)
                        else app.getString(R.string.msg_imported_warn, warn)
                    )
                },
                onFailure = { t ->
                    postMessage(app.getString(R.string.msg_import_failed, t.message ?: t.javaClass.simpleName))
                }
            )
            _busy.value = _busy.value.copy(importing = false)
        }
    }

    fun exportMidi(uri: Uri) {
        val p = _project.value ?: return
        if (_busy.value.exporting) return
        _busy.value = _busy.value.copy(exporting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = MidiFile.write(p)
                    app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: throw IOException(app.getString(R.string.msg_save_open_failed))
                }
            }
            result.fold(
                onSuccess = { postMessage(app.getString(R.string.msg_midi_exported)) },
                onFailure = { t -> postMessage(app.getString(R.string.msg_export_failed, t.message ?: t.javaClass.simpleName)) }
            )
            _busy.value = _busy.value.copy(exporting = false)
        }
    }

    /**
     * Renders the active track through the currently loaded SoundFont and
     * writes an MP3 or AAC file to [uri].
     */
    fun exportAudio(uri: Uri, format: AudioExportFormat) {
        val p = _project.value ?: return
        if (_busy.value.exporting) return
        if (p.tracks[activeTrackIndex()].notes.isEmpty()) {
            postMessage(app.getString(R.string.msg_export_no_notes))
            return
        }
        playback.pause()
        _busy.value = _busy.value.copy(exporting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // Each track renders through its own SoundFont; muted
                    // tracks are skipped and solo is honored, matching
                    // realtime playback.
                    val fallback = audio.soundFontFor(activeTrackIndex())
                    val pcm = AudioExporter.renderPcmMixed(
                        p,
                        { i -> if (i in p.tracks.indices) audio.soundFontFor(i) else fallback },
                        audio.currentUserVolume(),
                    )
                    if (pcm.isEmpty()) throw IOException(app.getString(R.string.msg_export_empty_audio))
                    when (format) {
                        AudioExportFormat.MP3 ->
                            app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                                AudioExporter.encodeMp3(pcm, out)
                            } ?: throw IOException(app.getString(R.string.msg_save_open_failed))
                        AudioExportFormat.AAC ->
                            app.contentResolver.openFileDescriptor(uri, "rwt")?.use { fd ->
                                AudioExporter.encodeAac(pcm, fd.fileDescriptor)
                            } ?: throw IOException(app.getString(R.string.msg_save_open_failed))
                    }
                }
            }
            result.fold(
                onSuccess = { postMessage(app.getString(R.string.msg_exported_format, format.label)) },
                onFailure = { t -> postMessage(app.getString(R.string.msg_export_failed, t.message ?: t.javaClass.simpleName)) }
            )
            _busy.value = _busy.value.copy(exporting = false)
        }
    }

    /**
     * Imports an SF2 file into the global library (stored under the app's
     * private `soundfonts/` directory with a unique name, so importing a new
     * file never overwrites an older one) and assigns it to the active track.
     */
    fun loadExternalSoundFont(uri: Uri) {
        if (_busy.value.soundFont) return
        _busy.value = _busy.value.copy(soundFont = true)
        val trackIndex = activeTrackIndex()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (name, _) = queryMeta(app.contentResolver, uri)
                    val displayName = name?.takeIf { it.isNotBlank() } ?: "SoundFont.sf2"
                    val stream = app.contentResolver.openInputStream(uri)
                        ?: throw IOException(app.getString(R.string.msg_file_open_failed))
                    // Streamed to disk and validated there: the bank does not
                    // have to fit in heap just to be installed.
                    val file = stream.use { storeSoundFont(it, displayName) }
                    file to displayName
                }
            }
            result.fold(
                onSuccess = { (file, displayName) ->
                    val source = Sf2Source.File(file.absolutePath)
                    val p = _project.value
                    if (p != null && trackIndex in p.tracks.indices) {
                        val track = p.tracks[trackIndex]
                        val newTracks = p.tracks.toMutableList().also {
                            it[trackIndex] = track.copy(soundFontPath = file.absolutePath)
                        }
                        val updated = p.copy(tracks = newTracks)
                        _project.value = updated
                        playback.setProject(updated)
                        audio.loadForTrack(trackIndex, source, track.presetIndex)
                    } else {
                        audio.loadForTrack(trackIndex, source)
                    }
                    _soundFontCustom.value = true
                    _soundFontFileName.value = file.name
                    refreshLibraryFonts()
                    postMessage(app.getString(R.string.msg_font_added, displayName))
                },
                onFailure = { t ->
                    postMessage(app.getString(R.string.msg_font_failed, t.message ?: t.javaClass.simpleName))
                }
            )
            _busy.value = _busy.value.copy(soundFont = false)
        }
    }

    // ---------------------------------------------------------------------
    // MIDI meta
    // ---------------------------------------------------------------------

    fun setMidiMeta(meta: MidiMeta) {
        val p = _project.value ?: return
        if (p.meta == meta) return
        pushUndo()
        _project.value = p.copy(meta = meta)
    }

    // ---------------------------------------------------------------------
    // External MIDI keyboard (USB / BLE)
    // ---------------------------------------------------------------------

    fun selectMidiDevice(id: Int?) = midiInput.connect(id)

    fun refreshMidiDevices() = midiInput.refreshDevices()

    fun toggleMidiRecording() {
        val on = !_midiRecording.value
        if (on) {
            midiRecordUndoPushed = false
            midiPendingNotes.clear()
            // The stopped-transport recording cursor starts here and advances
            // in real time while the user plays.
            midiArmMillis = SystemClock.uptimeMillis()
            midiArmStartTick = playheadTick()
        } else {
            flushPendingMidiNotes()
            audio.setSustainAll(false)
        }
        _midiRecording.value = on
        postMessage(if (on) app.getString(R.string.msg_midi_rec_on) else app.getString(R.string.msg_midi_rec_off))
    }

    private fun handleMidiInput(event: MidiInputEvent) {
        when (event) {
            is MidiInputEvent.NoteOn -> onHardwareNoteOn(event.pitch, event.velocity)
            is MidiInputEvent.NoteOff -> onHardwareNoteOff(event.pitch)
            is MidiInputEvent.Sustain -> audio.setSustainAll(event.on)
            is MidiInputEvent.ControlChange -> Unit
            is MidiInputEvent.PitchBend -> Unit
        }
    }

    private fun trackChannel(): Int = _project.value?.tracks?.getOrNull(activeTrackIndex())?.channel ?: 0

    /**
     * Live-auditions the incoming note and, while recording, remembers where it
     * started so the matching note-off can be turned into an edit.
     */
    private fun onHardwareNoteOn(pitch: Int, velocity: Int) {
        if (audio.isReady(activeTrackIndex())) audio.noteOn(activeTrackIndex(), pitch, velocity.coerceIn(1, 127), trackChannel())
        if (!_midiRecording.value) return
        // A retriggered key closes the previous note on this pitch first so a
        // fast repeat records two notes instead of overwriting the pending one.
        midiPendingNotes.remove(pitch)?.let { commitRecordedNote(pitch, it) }
        if (midiPendingNotes.size < 128) {
            midiPendingNotes[pitch] = MidiNoteStart(
                startTickRaw = recordClockTick(),
                velocity = velocity,
            )
        }
    }

    private fun onHardwareNoteOff(pitch: Int) {
        if (audio.isReady(activeTrackIndex())) audio.noteOff(activeTrackIndex(), pitch, trackChannel())
        if (!_midiRecording.value) return
        val pending = midiPendingNotes.remove(pitch) ?: return
        commitRecordedNote(pitch, pending)
    }

    private fun commitRecordedNote(pitch: Int, start: MidiNoteStart) {
        val p = _project.value ?: return
        // Note length comes from the recording clock (real elapsed time when
        // stopped, the playhead when playing), so keying a phrase records its
        // actual rhythm regardless of the transport state.
        val endTickRaw = recordClockTick()
        val duration = (endTickRaw - start.startTickRaw).roundToInt().coerceAtLeast(1)
        val snappedStart = snapIfNeeded(start.startTickRaw.toInt()).coerceAtLeast(0)
        val id = p.nextNoteId
        val note = Note(
            id = id,
            pitch = pitch.coerceIn(0, 127),
            startTick = snappedStart,
            durationTicks = duration,
            velocity = start.velocity.coerceIn(1, 127),
            channel = p.tracks[activeTrackIndex()].channel,
        )
        if (!midiRecordUndoPushed) {
            pushUndo()
            midiRecordUndoPushed = true
        }
        applyNotes(p.notes + note, p.copy(nextNoteId = id + 1))
        _selection.value = setOf(id)
    }

    /** Closes notes that never received a note-off, e.g. when disarming. */
    private fun flushPendingMidiNotes() {
        val pending = midiPendingNotes.toList()
        midiPendingNotes.clear()
        pending.forEach { (pitch, start) -> commitRecordedNote(pitch, start) }
    }

    // ---------------------------------------------------------------------
    // Share
    // ---------------------------------------------------------------------

    fun shareMidi() {
        val p = _project.value ?: return
        if (_busy.value.exporting) return
        _busy.value = _busy.value.copy(exporting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = MidiFile.write(p)
                    val dir = File(app.cacheDir, "shared").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    val name = suggestedFileName()
                    val file = File(dir, name)
                    file.writeBytes(bytes)
                    val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
                    uri to name
                }
            }
            result.fold(
                onSuccess = { (uri, name) ->
                    _uiCommands.tryEmit(UiCommand.Share(uri, "audio/midi", name))
                },
                onFailure = { t -> postMessage(app.getString(R.string.msg_share_failed, t.message ?: t.javaClass.simpleName)) },
            )
            _busy.value = _busy.value.copy(exporting = false)
        }
    }

    fun requestImport() {
        _uiCommands.tryEmit(UiCommand.ImportMidi)
    }

    fun requestExport() {
        _uiCommands.tryEmit(UiCommand.ExportMidi)
    }

    fun requestAudioExport(format: AudioExportFormat) {
        _uiCommands.tryEmit(UiCommand.ExportAudio(format))
    }

    // ---------------------------------------------------------------------
    // Project browser visibility
    // ---------------------------------------------------------------------

    fun openProjectBrowser() {
        refreshProjects()
        _projectBrowserVisible.value = true
    }

    fun dismissProjectBrowser() {
        _projectBrowserVisible.value = false
    }

    // ---------------------------------------------------------------------
    // Playing notes from the physical keyboard
    // ---------------------------------------------------------------------

    /**
     * Key-code → semitone offset from C, the DAW-standard two-row mapping
     * (A W S E D F T G Y H U J = one octave, K O L P ; = the next).
     */
    private fun pianoSemitone(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_A -> 0
        KeyEvent.KEYCODE_W -> 1
        KeyEvent.KEYCODE_S -> 2
        KeyEvent.KEYCODE_E -> 3
        KeyEvent.KEYCODE_D -> 4
        KeyEvent.KEYCODE_F -> 5
        KeyEvent.KEYCODE_T -> 6
        KeyEvent.KEYCODE_G -> 7
        KeyEvent.KEYCODE_Y -> 8
        KeyEvent.KEYCODE_H -> 9
        KeyEvent.KEYCODE_U -> 10
        KeyEvent.KEYCODE_J -> 11
        KeyEvent.KEYCODE_K -> 12
        KeyEvent.KEYCODE_O -> 13
        KeyEvent.KEYCODE_L -> 14
        KeyEvent.KEYCODE_P -> 15
        KeyEvent.KEYCODE_SEMICOLON -> 16
        else -> null
    }

    /** Octave shift applied by Z / X, in octaves from C4. */
    private var pianoOctave = 0
    /** Held piano keys: key-code → the pitch the key went down with. */
    private val heldPianoKeys = HashMap<Int, Int>()

    private fun isPianoKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_Z || keyCode == KeyEvent.KEYCODE_X ||
            pianoSemitone(keyCode) != null

    /** Plays (and, while armed, records) a note from a physical key press. */
    fun onPianoKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_Z -> {
                if (event.repeatCount == 0) pianoOctave = (pianoOctave - 1).coerceIn(-2, 2)
                return true
            }
            KeyEvent.KEYCODE_X -> {
                if (event.repeatCount == 0) pianoOctave = (pianoOctave + 1).coerceIn(-2, 2)
                return true
            }
        }
        val semitone = pianoSemitone(keyCode) ?: return false
        if (event.repeatCount > 0) return true
        if (heldPianoKeys.containsKey(keyCode)) return true
        val pitch = (60 + pianoOctave * 12 + semitone).coerceIn(0, 127)
        heldPianoKeys[keyCode] = pitch
        onHardwareNoteOn(pitch, _prefs.value.inputVelocity)
        return true
    }

    /** Releases the note a physical piano key started. */
    fun onPianoKeyUp(keyCode: Int): Boolean {
        val pitch = heldPianoKeys.remove(keyCode) ?: return false
        onHardwareNoteOff(pitch)
        return true
    }

    /** Releases every key-held note (app backgrounded, window lost, …). */
    private fun releaseHeldPianoKeys() {
        val pitches = heldPianoKeys.values.toList()
        heldPianoKeys.clear()
        pitches.forEach { onHardwareNoteOff(it) }
    }

    // ---------------------------------------------------------------------
    // External keyboard shortcuts
    // ---------------------------------------------------------------------

    /**
     * Handles a physical keyboard event. Returns true when the shortcut was
     * consumed. Plain typing is never intercepted because a focused text field
     * consumes its keys before the Activity sees them.
     */
    fun onShortcut(keyCode: Int, event: KeyEvent): Boolean {
        val ctrl = event.isCtrlPressed || event.isMetaPressed
        val shift = event.isShiftPressed
        if (ctrl) {
            return when (keyCode) {
                KeyEvent.KEYCODE_Z -> { if (shift) redo() else undo(); true }
                KeyEvent.KEYCODE_Y -> { redo(); true }
                KeyEvent.KEYCODE_C -> { copySelection(); true }
                KeyEvent.KEYCODE_X -> { cutSelection(); true }
                KeyEvent.KEYCODE_V -> { pasteAtPlayhead(); true }
                KeyEvent.KEYCODE_A -> { selectAll(); true }
                KeyEvent.KEYCODE_D -> { duplicateSelection(); true }
                KeyEvent.KEYCODE_S -> { if (shift) shareMidi() else saveNow(); true }
                KeyEvent.KEYCODE_N -> { newProject(); true }
                KeyEvent.KEYCODE_O -> { requestImport(); true }
                KeyEvent.KEYCODE_E -> { requestExport(); true }
                KeyEvent.KEYCODE_P -> { openProjectBrowser(); true }
                KeyEvent.KEYCODE_L -> { toggleLoop(); true }
                KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS -> {
                    _viewCommands.tryEmit(ViewCommand.ZoomIn); true
                }
                KeyEvent.KEYCODE_MINUS -> { _viewCommands.tryEmit(ViewCommand.ZoomOut); true }
                KeyEvent.KEYCODE_0 -> { _viewCommands.tryEmit(ViewCommand.Fit); true }
                KeyEvent.KEYCODE_TAB -> { cycleTab(if (shift) -1 else 1); true }
                KeyEvent.KEYCODE_PAGE_DOWN -> { cycleTab(1); true }
                KeyEvent.KEYCODE_PAGE_UP -> { cycleTab(-1); true }
                else -> false
            }
        }
        // Plain letter keys play the piano (Z/X shift the octave).
        if (isPianoKey(keyCode)) return onPianoKeyDown(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> {
                if (event.repeatCount == 0) togglePlayback()
                true
            }
            KeyEvent.KEYCODE_R -> { toggleMidiRecording(); true }
            KeyEvent.KEYCODE_ESCAPE -> { escapeAction(); true }
            KeyEvent.KEYCODE_HOME -> { seekTo(0.0); true }
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL ->
                _selection.value.isNotEmpty().also { if (it) deleteSelection() }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (_selection.value.isNotEmpty()) nudgeSelection(-1, 0)
                else seekByGrid(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (_selection.value.isNotEmpty()) nudgeSelection(1, 0)
                else seekByGrid(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> nudgeSelection(0, if (shift) 12 else 1)
            KeyEvent.KEYCODE_DPAD_DOWN -> nudgeSelection(0, if (shift) -12 else -1)
            else -> false
        }
    }

    /** Moves the playhead by one grid step (or a quarter note when snap is off). */
    private fun seekByGrid(direction: Int) {
        val p = _project.value ?: return
        val grid = _prefs.value.grid
        val step = if (grid.isGrid) grid.ticks(p.ppq) else (p.ppq / 4).coerceAtLeast(1)
        val next = (playheadTick().toInt() + direction * step).coerceAtLeast(0)
        seekTo(next.toDouble())
    }

    fun cycleTab(delta: Int) {
        val size = _tabs.value.size
        if (size <= 1) return
        val next = ((_activeTabIndex.value + delta) % size + size) % size
        switchTab(next)
    }

    private fun escapeAction() {
        if (playback.isPlaying.value) {
            stopPlayback()
        } else if (_trackPickerVisible.value) {
            _trackPickerVisible.value = false
        } else if (_inspectorNoteId.value != null) {
            _inspectorNoteId.value = null
        } else if (_selection.value.isNotEmpty()) {
            clearSelection()
        }
    }

    private fun nudgeSelection(barDirection: Int, semitones: Int): Boolean {
        val p = _project.value ?: return false
        val ids = _selection.value
        if (ids.isEmpty()) return false
        if (semitones != 0) {
            transposeSelection(semitones)
            return true
        }
        val step = duplicateStepTicks(p)
        val moved = p.notes.map { n ->
            if (n.id in ids) n.shifted(barDirection * step, 0).clampInsideSong() else n
        }
        if (moved == p.notes) return true
        pushUndo()
        applyNotes(moved, p)
        return true
    }

    // ---------------------------------------------------------------------
    // Persistence / lifecycle
    // ---------------------------------------------------------------------

    fun saveNow() {
        autosaveJob?.cancel()
        viewModelScope.launch { saveInternal() }
    }

    fun onBackground() {
        releaseHeldPianoKeys()
        playback.pause()
        midiInput.sendAllNotesOff()
        audio.allNotesOffAll()
        saveNow()
    }

    /**
     * Reopens the workspace that was open last time. On first launch (or after
     * an upgrade) the legacy single-session autosave is migrated into a project.
     */
    private suspend fun restoreWorkspace() {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val migrated = ProjectRepository.migrateLegacy(app)
                val workspace = ProjectRepository.loadWorkspace(app)
                var ids = workspace.openIds.filter { ProjectRepository.exists(app, it) }
                if (ids.isEmpty() && migrated != null) ids = listOf(migrated)
                val tabs = ids.mapNotNull { id ->
                    ProjectRepository.load(app, id).getOrNull()?.let { data ->
                        TabState(
                            id = id,
                            project = data.project,
                            selection = emptySet(),
                            viewport = data.viewport,
                            undo = emptyList(),
                            redo = emptyList(),
                            clipboard = emptyList(),
                            clipboardBaseTick = 0,
                        )
                    }
                }
                Triple(tabs, workspace.prefs, workspace.activeIndex)
            }
        }
        result.fold(
            onSuccess = { (tabs, prefs, active) ->
                _prefs.value = prefs
                _tabs.value = tabs
                _boot.value = BootState.Ready(tabs.isNotEmpty())
                autosaveEnabled = true
                // Prefs may arrive after a stored SoundFont finished loading;
                // make sure its saved volume is applied once they are known.
                if (_soundFontCustom.value) audio.setVolume(prefs.soundFontVolume)
                if (tabs.isNotEmpty()) {
                    activateTab(active.coerceIn(0, tabs.size - 1))
                    _autosave.value = AutosaveState.Saved(System.currentTimeMillis())
                    postMessage(app.getString(R.string.msg_restored_last))
                }
                runPendingImport()
            },
            onFailure = { t ->
                _boot.value = BootState.Ready(false)
                autosaveEnabled = true
                postMessage(app.getString(R.string.msg_restore_failed, t.message ?: t.javaClass.simpleName))
                runPendingImport()
            },
        )
    }

    private fun runPendingImport() {
        val uri = pendingImport ?: return
        pendingImport = null
        importMidi(uri)
    }

    private fun scheduleAutosave() {
        autosaveJob?.cancel()
        autosaveJob = viewModelScope.launch {
            delay(650)
            saveInternal()
        }
    }

    /** Fire-and-forget save of a specific (possibly inactive) tab. */
    private fun persistTab(tab: TabState) {
        viewModelScope.launch { persistTabNow(tab) }
    }

    private suspend fun persistTabNow(tab: TabState) {
        val snapshot = AutosaveData(
            project = tab.project,
            viewport = tab.viewport,
            prefs = _prefs.value,
            savedAtMillis = System.currentTimeMillis(),
        )
        withContext(Dispatchers.IO) { ProjectRepository.save(app, tab.id, snapshot) }
    }

    private suspend fun saveInternal() {
        if (!autosaveEnabled) return
        val project = _project.value ?: return
        val id = _tabs.value.getOrNull(_activeTabIndex.value)?.id ?: return
        val snapshot = AutosaveData(
            project = project,
            viewport = _viewport.value,
            prefs = _prefs.value,
            savedAtMillis = System.currentTimeMillis(),
        )
        _autosave.value = AutosaveState.Saving
        val result = withContext(Dispatchers.IO) { ProjectRepository.save(app, id, snapshot) }
        _autosave.value = result.fold(
            onSuccess = { AutosaveState.Saved(snapshot.savedAtMillis) },
            onFailure = { AutosaveState.Failed(it.message ?: app.getString(R.string.msg_autosave_failed)) }
        )
        persistWorkspace()
    }

    private fun persistWorkspace() {
        val state = WorkspaceState(
            openIds = _tabs.value.map { it.id },
            activeIndex = _activeTabIndex.value,
            prefs = _prefs.value,
        )
        viewModelScope.launch { withContext(Dispatchers.IO) { ProjectRepository.saveWorkspace(app, state) } }
    }

    override fun onCleared() {
        autosaveJob?.cancel()
        previewJobs.values.forEach { it.cancel() }
        midiInput.shutdown()
        playback.shutdown()
        audio.shutdown()
        super.onCleared()
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun applyNotes(newNotes: List<Note>, base: Project) {
        val maxId = newNotes.maxOfOrNull { it.id } ?: 0L
        val updated = base.withActiveNotes(newNotes).copy(
            nextNoteId = maxOf(base.nextNoteId, maxId + 1)
        )
        _project.value = updated
        val ids = updated.notes.mapTo(HashSet()) { it.id }
        _selection.value = _selection.value.filterTo(LinkedHashSet()) { it in ids }
        playback.setProject(updated)
    }

    private fun selectedNotes(): List<Note> {
        val p = _project.value ?: return emptyList()
        val ids = _selection.value
        return p.notes.filter { it.id in ids }
    }

    private fun pushUndo() {
        val p = _project.value ?: return
        undoStack.addLast(snapshotOf(p))
        while (undoStack.size > 60) undoStack.removeFirst()
        redoStack.clear()
        updateHistoryCounts()
    }

    private fun snapshotOf(p: Project): EditSnapshot = EditSnapshot(
        notes = p.notes,
        bpm = p.bpm,
        timeSignature = p.timeSignature,
        timeSignatures = p.timeSignatures,
        tempoChanges = p.tempoChanges,
        meta = p.meta,
    )

    private fun restoreSnapshot(snapshot: EditSnapshot) {
        val p = _project.value ?: return
        val updated = p.copy(
            bpm = snapshot.bpm,
            timeSignature = snapshot.timeSignature,
            timeSignatures = snapshot.timeSignatures,
            tempoChanges = snapshot.tempoChanges,
            meta = snapshot.meta,
        ).withActiveNotes(snapshot.notes)
        _project.value = updated
        val ids = snapshot.notes.mapTo(HashSet()) { it.id }
        _selection.value = _selection.value.filterTo(LinkedHashSet()) { it in ids }
        playback.setProject(updated)
    }

    private fun updateHistoryCounts() {
        _undoCount.value = undoStack.size
        _redoCount.value = redoStack.size
    }

    private fun duplicateStepTicks(p: Project): Int {
        val grid = _prefs.value.grid
        return if (grid != GridUnit.OFF) grid.ticks(p.ppq)
        else _prefs.value.inputDuration.ticks(p.ppq)
    }

    private fun snapIfNeeded(tick: Int): Int {
        val p = _project.value ?: return tick
        return if (_prefs.value.snapEnabled) snapTick(tick, _prefs.value.grid, p.ppq) else tick
    }

    private fun postMessage(text: String) {
        messages.trySend(text)
    }

    private fun queryMeta(resolver: ContentResolver, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        if (name == null) name = uri.lastPathSegment?.substringAfterLast('/')
        return name to size
    }

    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException(app.getString(R.string.msg_file_too_large))
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    // ---------------------------------------------------------------------
    // SoundFont storage
    // ---------------------------------------------------------------------

    private fun soundFontDir(): File = File(app.filesDir, "soundfonts").apply { mkdirs() }

    private fun soundFontFile(): File = File(soundFontDir(), "custom.sf2")

    /**
     * Streams the chosen SF2 into app-private storage so it survives
     * restarts. The original file on the device is never touched.
     *
     * Each import gets a unique file name (timestamp + display name), so a
     * new import adds to the global library instead of overwriting the
     * previous font. The copy is written to a temp file, parsed there and
     * only then swapped in, so a broken or oversized bank never lands in the
     * library and a large file never has to fit in memory twice.
     */
    private fun storeSoundFont(input: InputStream, displayName: String): File {
        val dir = soundFontDir()
        val temp = File(dir, "import.tmp")
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_SOUNDFONT_FILE_BYTES) {
                        throw IOException(app.getString(R.string.msg_file_too_large))
                    }
                    out.write(buffer, 0, n)
                }
            }
            if (temp.length() == 0L) throw IOException(app.getString(R.string.msg_file_empty))
            // Validate the copy before adding it to the library.
            SoundFontLoader.loadBank(temp)
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.JAPAN).format(Date())
        val base = displayName.substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "SoundFont" }
            .take(60)
        val target = File(dir, "import_${stamp}_$base.sf2")
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        return target
    }

    /**
     * Legacy cleanup: versions before the global library kept one global
     * `custom.sf2`. The file stays usable (it can be assigned from the
     * library picker by importing again); a broken copy is removed.
     */
    private fun registerLegacyStoredFont() {
        val file = soundFontFile()
        if (!file.isFile || file.length() == 0L) return
        if (runCatching { SoundFontLoader.loadBank(file) }.isFailure) {
            soundFontDir().listFiles()?.forEach { if (it.name != "import.tmp") it.delete() }
        }
    }

    fun autosaveLabel(): String = when (val s = _autosave.value) {
        AutosaveState.Idle -> app.getString(R.string.msg_unsaved)
        AutosaveState.Saving -> app.getString(R.string.status_autosaving)
        is AutosaveState.Saved -> {
            val f = SimpleDateFormat("HH:mm:ss", Locale.JAPAN)
            app.getString(R.string.msg_autosave_at, f.format(Date(s.atMillis)))
        }
        is AutosaveState.Failed -> app.getString(R.string.status_autosave_error)
    }

    fun trackLabel(index: Int): String {
        val p = _project.value ?: return "Track ${index + 1}"
        val t = p.tracks.getOrNull(index) ?: return "Track ${index + 1}"
        return "${index + 1}. ${t.name} (${t.noteCount})"
    }

    fun pitchLabel(pitch: Int): String = noteName(pitch)
}
