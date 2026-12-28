package com.longapp.nf274slaser

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : ComponentActivity() {

    private lateinit var bleClient: Nf274sBleClient
    private lateinit var repo: ProjectRepository
    private lateinit var driveSync: GoogleDriveSyncManager
    private lateinit var voiceEngine: SInNeuralVoiceEngine

    private val prefs by lazy { getSharedPreferences("sin_prefs", Context.MODE_PRIVATE) }
    private val mainScope = CoroutineScope(Dispatchers.Main)
    private var autoSyncJob: Job? = null

    private val themeModeState = mutableStateOf(SInThemeMode.LIGHT)
    private val surveyProjectsState = mutableStateListOf<SurveyProject>()
    private val projectsState = mutableStateListOf<FloorPlanProject>()
    private val deletedProjectsMap = LinkedHashMap<String, Long>()
    private val deletedDrawingsMap = LinkedHashMap<String, Long>()
    private val activeProjectIdState = mutableStateOf("")
    private val selectedWallIdState = mutableStateOf<String?>(null)
    private val selectedBeamIdState = mutableStateOf<String?>(null)
    private val laserTargetState = mutableStateOf<LaserTarget>(LaserTarget.NewWall)
    private val nextAngleDegState = mutableStateOf(0f)
    private val drawLineModeState = mutableStateOf(false)
    private val snapOrthoState = mutableStateOf(true)
    private val canvasModeState = mutableStateOf(CanvasInteractionMode.SKETCH)
    private val sketchAnchorPinState = mutableStateOf<Offset?>(null)
    private val boldrAutoScaleState = mutableStateOf(true)
    private val boldrKeepOrthoState = mutableStateOf(true)
    private val boldrAutoAdvanceState = mutableStateOf(true)
    private val flipEdgeAnchorState = mutableStateOf(false)
    private val fitTriggerState = mutableStateOf(0)

    private val lastMmState = mutableStateOf<Int?>(null)
    private val toastState = mutableStateOf("CHẠM LÊN MẶT BẰNG ĐỂ CHỌN HƯỚNG · BẤM ĐO NF-274S")
    private val cloudStatusState = mutableStateOf("LOCAL SAVED")
    private val voiceState = mutableStateOf(true)
    private val voiceStyleState = mutableStateOf("mm")
    private val voiceUnitState = mutableStateOf(true)
    private val invertBasisState = mutableStateOf(false)
    private val triAState = mutableStateOf("")
    private val triBState = mutableStateOf("")
    private val triDiagState = mutableStateOf("")
    private val showAngleDialogState = mutableStateOf(false)

    private val pcHostState = mutableStateOf("")
    private val pushSingleToPcState = mutableStateOf(true)
    private val pcOnlineState = mutableStateOf(false)
    private val pcStatusState = mutableStateOf("CHƯA NỐI SKETCHUP PC")

    private val googleAccountState = mutableStateOf(GoogleAccountState())
    private val driveFilesState = mutableStateListOf<DriveFileSummary>()

    // GitHub OTA Update state
    private val githubRepoState = mutableStateOf(GitHubUpdater.DEFAULT_REPO)
    private val updateInfoState = mutableStateOf<GitHubReleaseInfo?>(null)
    private val updateStatusState = mutableStateOf("SẴN SÀNG KIỂM TRA GITHUB RELEASES")
    private val updateProgressState = mutableStateOf(-1)

    private var pendingExportContent: String = ""
    private var pendingExportFilename: String = ""
    private var pendingBleAction: (() -> Unit)? = null

    private val saveDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(pendingExportContent.toByteArray(Charsets.UTF_8))
                }
                toastState.value = "SAVED: $pendingExportFilename"
            } catch (e: Exception) {
                toastState.value = "ERR SAVE: ${e.message}"
            }
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        val action = pendingBleAction
        pendingBleAction = null
        if (granted.values.all { it }) {
            action?.invoke() ?: bleClient.startScan()
        } else {
            toastState.value = "CẦN CẤP QUYỀN BLUETOOTH & VỊ TRÍ TRONG CÀI ĐẶT ỨNG DỤNG"
        }
    }

    private fun activeProject(): FloorPlanProject =
        projectsState.find { it.id == activeProjectIdState.value } ?: projectsState.first()

    private fun activeSurveyProject(): SurveyProject {
        val cur = activeProject()
        return surveyProjectsState.find { it.id == cur.projectId }
            ?: surveyProjectsState.firstOrNull()
            ?: SurveyProject(id = DEFAULT_SURVEY_PROJECT_ID, name = DEFAULT_SURVEY_PROJECT_NAME)
    }

    private fun isParentProjectLocked(projectId: String): Boolean =
        surveyProjectsState.find { it.id == projectId }?.locked == true

    private fun applyHideStatusBar() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyHideStatusBar()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyHideStatusBar()

        // Disable Xiaomi MIUI / HyperOS Auto Force Dark on the window hierarchy so Light theme ink is never inverted to white
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.decorView.isForceDarkAllowed = false
            (window.decorView as? ViewGroup)?.let { root ->
                for (i in 0 until root.childCount) {
                    root.getChildAt(i).isForceDarkAllowed = false
                }
            }
        }

        repo = ProjectRepository(this)
        driveSync = GoogleDriveSyncManager(this)
        voiceEngine = SInNeuralVoiceEngine(this)

        themeModeState.value = SInThemeMode.fromKey(prefs.getString("theme_mode", "light"))

        val ws = repo.loadWorkspace()
        surveyProjectsState.clear()
        surveyProjectsState.addAll(ws.projects)
        projectsState.clear()
        projectsState.addAll(ws.drawings)
        deletedProjectsMap.clear()
        deletedProjectsMap.putAll(ws.deletedProjects)
        deletedDrawingsMap.clear()
        deletedDrawingsMap.putAll(ws.deletedDrawings)

        activeProjectIdState.value = prefs.getString("active_project_id", ws.drawings.first().id)
            ?.takeIf { id -> ws.drawings.any { it.id == id } } ?: ws.drawings.first().id
        canvasModeState.value = if (activeProject().walls.isEmpty()) CanvasInteractionMode.SKETCH else CanvasInteractionMode.ASSIGN

        pcHostState.value = prefs.getString("pc_host", "") ?: ""
        pushSingleToPcState.value = prefs.getBoolean("push_pc", true)
        if (!prefs.getBoolean("voice_migrated_v27", false)) {
            prefs.edit()
                .putBoolean("voice", true)
                .putString("voice_style", "mm")
                .putBoolean("voice_unit", true)
                .putBoolean("voice_migrated_v27", true)
                .apply()
        }
        voiceState.value = prefs.getBoolean("voice", true)
        voiceStyleState.value = prefs.getString("voice_style", "mm") ?: "mm"
        voiceUnitState.value = prefs.getBoolean("voice_unit", true)
        invertBasisState.value = prefs.getBoolean("invert_basis", false)
        githubRepoState.value = prefs.getString("github_repo", GitHubUpdater.DEFAULT_REPO) ?: GitHubUpdater.DEFAULT_REPO
        googleAccountState.value = driveSync.loadAccountState()

        // Silent background PC workspace sync + Drive file list + GitHub update check on startup
        mainScope.launch {
            delay(1000L)
            if (pcHostState.value.isNotBlank()) {
                val (ok, msg) = SketchUpLanClient.pingPc(pcHostState.value.trim())
                pcOnlineState.value = ok
                pcStatusState.value = msg
                if (ok) syncWorkspaceWithPc(silent = true)
            }
            delay(500L)
            if (googleAccountState.value.signedIn) {
                val files = driveSync.listDriveProjects()
                if (files.isNotEmpty()) {
                    driveFilesState.clear()
                    driveFilesState.addAll(files)
                }
            }
            delay(500L)
            checkGitHubUpdate(silent = true)
        }

        bleClient = Nf274sBleClient(
            context = this,
            onDistanceMm = { mm -> onIncomingLaserMm(mm) },
            onMessage = { msg -> toastState.value = msg }
        )

        setContent {
            val connected by bleClient.connected.collectAsState()
            val devName by bleClient.deviceName.collectAsState()
            val bleStatus by bleClient.statusText.collectAsState()
            val scanning by bleClient.isScanning.collectAsState()
            val scannedDevices by bleClient.scannedDevices.collectAsState()
            val showAllBle by bleClient.showAllBle.collectAsState()
            val totalBleSeen by bleClient.totalBleSeen.collectAsState()
            val statusS1 by bleClient.statusS1.collectAsState()
            val statusS0 by bleClient.statusS0.collectAsState()
            val continuousMode by bleClient.continuousMode.collectAsState()
            val singleShotBusy by bleClient.singleShotBusy.collectAsState()
            val liveMm by bleClient.liveMm.collectAsState()
            val laserOn by bleClient.laserOn.collectAsState()
            val basisMode = if (statusS0 == null) "unknown" else {
                // Hardware-verified on NF27-XHXXKB: S0 bit 6 (0x40) -> 1 = Rear (ĐUÔI), 0 = Front (ĐẦU)
                val rawRear = ((statusS0 ?: 0) and 0x40) != 0
                val rear = if (invertBasisState.value) !rawRear else rawRear
                if (rear) "rear" else "front"
            }
            val rawStatusHex = "${if (laserOn) "LASER:ON" else "LASER:OFF"} · S0:${statusS0?.let { "%02X".format(it) } ?: "--"}"

            val palette = paletteFor(themeModeState.value)
            val project = activeProject()
            val curSurveyProj = activeSurveyProject()

            SInAppRoot(
                palette = palette,
                project = project,
                activeSurveyProject = curSurveyProj,
                surveyProjects = surveyProjectsState,
                allProjects = projectsState,
                selectedWallId = selectedWallIdState.value,
                selectedBeamId = selectedBeamIdState.value,
                laserTarget = laserTargetState.value,
                nextAngleDeg = nextAngleDegState.value,
                drawLineMode = drawLineModeState.value,
                snapOrtho = snapOrthoState.value,
                canvasMode = canvasModeState.value,
                sketchAnchorPin = sketchAnchorPinState.value,
                boldrAutoScale = boldrAutoScaleState.value,
                boldrKeepOrtho = boldrKeepOrthoState.value,
                boldrAutoAdvance = boldrAutoAdvanceState.value,
                flipEdgeAnchor = flipEdgeAnchorState.value,
                fitTrigger = fitTriggerState.value,
                bleConnected = connected,
                bleDeviceName = devName,
                bleStatus = bleStatus,
                bleScanning = scanning,
                scannedDevices = scannedDevices,
                showAllBle = showAllBle,
                totalBleSeen = totalBleSeen,
                lastMm = lastMmState.value,
                liveMm = liveMm,
                continuousMode = continuousMode,
                singleShotBusy = singleShotBusy,
                laserOn = laserOn,
                toastMsg = toastState.value,
                cloudStatus = cloudStatusState.value,
                voiceEnabled = voiceState.value,
                voiceStyle = voiceStyleState.value,
                voiceUnit = voiceUnitState.value,
                basisMode = basisMode,
                rawStatusHex = rawStatusHex,
                showAngleDialog = showAngleDialogState.value,
                triA = triAState.value,
                triB = triBState.value,
                triDiag = triDiagState.value,
                pcHost = pcHostState.value,
                pushSingleToPc = pushSingleToPcState.value,
                pcOnline = pcOnlineState.value,
                pcStatus = pcStatusState.value,
                googleAccount = googleAccountState.value,
                driveFiles = driveFilesState,
                githubRepo = githubRepoState.value,
                updateInfo = updateInfoState.value,
                updateStatus = updateStatusState.value,
                updateProgress = updateProgressState.value,
                onThemeChange = { mode ->
                    themeModeState.value = mode
                    prefs.edit().putString("theme_mode", mode.key).apply()
                },
                onSelectWall = { id ->
                    selectedWallIdState.value = id
                    flipEdgeAnchorState.value = false
                    if (id != null) {
                        laserTargetState.value = LaserTarget.WallLength(id)
                        val wIdx = activeProject().walls.indexOfFirst { it.id == id } + 1
                        toastState.value = "CHỌN CẠNH W$wIdx → BẤM ĐO TRÊN THƯỚC LASER HOẶC NHẬP SỐ"
                    } else if (laserTargetState.value !is LaserTarget.CeilingCT) {
                        laserTargetState.value = LaserTarget.NewWall
                    }
                },
                onSelectBeam = { id ->
                    selectedBeamIdState.value = id
                    if (id == null && laserTargetState.value !is LaserTarget.CeilingCT) {
                        laserTargetState.value = LaserTarget.NewWall
                    }
                },
                onSetCanvasMode = { mode ->
                    canvasModeState.value = mode
                    if (mode == CanvasInteractionMode.SKETCH) {
                        selectedWallIdState.value = null
                        selectedBeamIdState.value = null
                        laserTargetState.value = LaserTarget.NewWall
                        toastState.value = "PHÁC THẢO: CHẠM TỪNG GÓC HOẶC BẤM [▭ HCN] / [⌐ CHỮ L]"
                    } else if (mode == CanvasInteractionMode.ASSIGN) {
                        sketchAnchorPinState.value = null
                        if (selectedWallIdState.value == null) {
                            val firstUnmeasured = activeProject().walls.firstOrNull { !it.isMeasured } ?: activeProject().walls.firstOrNull()
                            if (firstUnmeasured != null) {
                                selectedWallIdState.value = firstUnmeasured.id
                                laserTargetState.value = LaserTarget.WallLength(firstUnmeasured.id)
                            }
                        }
                        toastState.value = "CHẠM CHỌN CẠNH → BẤM THƯỚC ĐO (XANH = ĐÃ CHỐT)"
                    } else {
                        sketchAnchorPinState.value = null
                        selectedWallIdState.value = null
                        laserTargetState.value = LaserTarget.NewWall
                        toastState.value = "CHẠM LÊN BẢN VẼ CHỈ HƯỚNG → BẤM ĐO TỪNG CẠNH"
                    }
                },
                onSketchTapWorld = { wx, wy, closedLoop -> handleSketchTapWorld(wx, wy, closedLoop) },
                onCreateDraftPreset = { kind -> applyDraftPreset(kind) },
                onClearDraftWalls = { clearDraftWalls() },
                onToggleBoldrAutoScale = { boldrAutoScaleState.value = !boldrAutoScaleState.value },
                onToggleBoldrKeepOrtho = { boldrKeepOrthoState.value = !boldrKeepOrthoState.value },
                onToggleBoldrAutoAdvance = { boldrAutoAdvanceState.value = !boldrAutoAdvanceState.value },
                onFlipEdgeAnchor = {
                    flipEdgeAnchorState.value = !flipEdgeAnchorState.value
                    toastState.value = if (flipEdgeAnchorState.value) "ĐẢO MỐC CỐ ĐỊNH CẠNH (←)" else "MỐC CỐ ĐỊNH CẠNH (→)"
                },
                onApplyManualWallLength = { wallId, mm -> applyBoldrWallMeasure(wallId, mm, fromLaser = false) },
                onSelectNextUnmeasured = {
                    val cur = activeProject()
                    val nextId = cur.findNextUnmeasuredWallId(selectedWallIdState.value ?: "")
                        ?: cur.walls.firstOrNull()?.id
                    if (nextId != null) {
                        selectedWallIdState.value = nextId
                        selectedBeamIdState.value = null
                        flipEdgeAnchorState.value = false
                        laserTargetState.value = LaserTarget.WallLength(nextId)
                        canvasModeState.value = CanvasInteractionMode.ASSIGN
                        val idx = cur.walls.indexOfFirst { it.id == nextId } + 1
                        toastState.value = "ĐANG CHỌN CẠNH W$idx → BẤM THƯỚC ĐO"
                    }
                },
                onSetLaserTarget = { tgt ->
                    laserTargetState.value = tgt
                    toastState.value = "TARGET: ${tgt.hint.uppercase()}"
                },
                onSetNextAngle = { deg ->
                    nextAngleDegState.value = deg
                    toastState.value = "HƯỚNG ĐO: ${deg.roundToInt()}°"
                },
                onSetDrawLineMode = { isLine ->
                    drawLineModeState.value = isLine
                    toastState.value = if (isLine) "CHẾ ĐỘ: NÉT LINE (2D)" else "CHẾ ĐỘ: VẼ TƯỜNG LIỀN MẠCH"
                },
                onToggleSnapOrtho = { snapOrthoState.value = !snapOrthoState.value },
                onAddWallMm = { mm -> addWallToProject(mm) },
                onClosePolygon = { closeFloorPlanPolygon() },
                onUndoWall = { undoLastWall() },
                onUpdateProject = { updated -> mutateActiveProject(updated) },
                onAddBeam = { addBeamToProject() },
                onMoveBeam = { bId, cx, cy ->
                    val cur = activeProject()
                    mutateActiveProject(
                        cur.copy(
                            beams = cur.beams.map { if (it.id == bId) it.copy(cx = cx, cy = cy) else it },
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                },
                onSwitchProject = { id ->
                    activeProjectIdState.value = id
                    selectedWallIdState.value = null
                    selectedBeamIdState.value = null
                    laserTargetState.value = LaserTarget.NewWall
                    prefs.edit().putString("active_project_id", id).apply()
                    fitTriggerState.value = fitTriggerState.value + 1
                },
                onCreateSurveyProject = { name -> createSurveyProject(name) },
                onRenameSurveyProject = { id, name -> renameSurveyProject(id, name) },
                onToggleSurveyProjectLock = { id -> toggleSurveyProjectLock(id) },
                onDeleteSurveyProject = { id -> deleteSurveyProject(id) },
                onCreateDrawingInProject = { projId, name -> createDrawingInProject(projId, name) },
                onToggleDrawingLock = { drawId -> toggleDrawingLock(drawId) },
                onDeleteDrawing = { drawId -> deleteDrawing(drawId) },
                onSyncWorkspaceWithPc = { syncWorkspaceWithPc(silent = false) },
                onTriggerFit = { fitTriggerState.value = fitTriggerState.value + 1 },
                onScanBle = { ensureBlePermissionsThen { bleClient.startScan() } },
                onToggleShowAllBle = { bleClient.setShowAllBle(!showAllBle) },
                onOpenBleAppSettings = { openAppSettings() },
                onConnectBle = { addr ->
                    prefs.edit().putString("last_mac", addr).apply()
                    ensureBlePermissionsThen { bleClient.connect(addr) }
                },
                onReconnectBle = {
                    val mac = prefs.getString("last_mac", null)
                    ensureBlePermissionsThen {
                        if (mac != null) bleClient.connect(mac) else bleClient.startScan()
                    }
                },
                onDisconnectBle = { bleClient.disconnect() },
                onTriggerMeasure = { bleClient.triggerSingleMeasure() },
                onToggleContinuous = {
                    if (bleClient.continuousMode.value) bleClient.stopContinuous()
                    else bleClient.startContinuous()
                },
                onTakeLive = { bleClient.takeLiveMeasurement() },
                onLaserOn = { bleClient.toggleAimLaser() },
                onLaserOff = { bleClient.stopContinuous() },
                onToggleVoice = {
                    voiceState.value = it
                    prefs.edit().putBoolean("voice", it).apply()
                },
                onToggleVoiceUnit = {
                    voiceUnitState.value = it
                    prefs.edit().putBoolean("voice_unit", it).apply()
                },
                onSetVoiceStyle = { st ->
                    voiceStyleState.value = st
                    prefs.edit().putString("voice_style", st).apply()
                },
                onTestVoice = {
                    speakMmVietnamese(lastMmState.value ?: 3450)
                },
                onToggleBasisInvert = {
                    invertBasisState.value = !invertBasisState.value
                    prefs.edit().putBoolean("invert_basis", invertBasisState.value).apply()
                },
                onQueryState = { bleClient.sendState() },
                onOpenAngleDialog = {
                    val lastWall = activeProject().walls.find { it.id == selectedWallIdState.value }
                        ?: activeProject().walls.lastOrNull()
                    if (triAState.value.isBlank() && lastWall != null) {
                        triAState.value = lastWall.lengthMm.toString()
                    }
                    showAngleDialogState.value = true
                },
                onDismissAngleDialog = { showAngleDialogState.value = false },
                onTriValuesChange = { a, b, c ->
                    triAState.value = a; triBState.value = b; triDiagState.value = c
                },
                onApplyTriAngle = { angleDeg, wallBMm ->
                    nextAngleDegState.value = angleDeg
                    if (wallBMm != null && wallBMm >= 50) {
                        addWallToProject(wallBMm)
                        toastState.value = "GÓC CHÉO ${String.format(Locale.US, "%.1f", angleDeg)}° · +${wallBMm}MM"
                    } else {
                        toastState.value = "ĐÃ XOAY HƯỚNG: ${String.format(Locale.US, "%.1f", angleDeg)}°"
                    }
                    showAngleDialogState.value = false
                },
                onPcHostChange = {
                    pcHostState.value = it
                    prefs.edit().putString("pc_host", it).apply()
                },
                onPushSingleToggle = {
                    pushSingleToPcState.value = it
                    prefs.edit().putBoolean("push_pc", it).apply()
                },
                onDiscoverPc = { discoverPc() },
                onPingPc = { pingPc() },
                onPushPlanToSketchUp = { mode -> pushCurrentPlanToSketchUp(mode) },
                onExportAction = { fmt, share -> handleExport(fmt, share) },
                onGoogleSignIn = { url, email, pwd -> performGoogleSignIn(url, email, pwd) },
                onGoogleSignOut = {
                    driveSync.signOut()
                    googleAccountState.value = driveSync.loadAccountState()
                    toastState.value = "SIGNED OUT GOOGLE"
                },
                onToggleAutoSync = { en ->
                    driveSync.setAutoSync(en)
                    googleAccountState.value = driveSync.loadAccountState()
                },
                onSyncDriveNow = { syncNowToDrive(activeProject()) },
                onLoadDriveList = { loadDriveFiles() },
                onRestoreDriveFile = { fid -> restoreFromDrive(fid) },
                onGithubRepoChange = { r ->
                    githubRepoState.value = r
                    prefs.edit().putString("github_repo", r.trim()).apply()
                },
                onCheckGitHubUpdate = { checkGitHubUpdate(silent = false) },
                onInstallGitHubUpdate = { installGitHubUpdate() }
            )
        }
    }

    override fun onDestroy() {
        bleClient.disconnect()
        voiceEngine.shutdown()
        super.onDestroy()
    }

    private fun ensureBlePermissionsThen(action: () -> Unit) {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingBleAction = action
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun openAppSettings() {
        try {
            val intent = Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            toastState.value = "ERR SETTINGS: ${e.message}"
        }
    }

    private fun mutateActiveProject(updated: FloorPlanProject) {
        val parentProj = surveyProjectsState.find { it.id == updated.projectId }
        val p = updated.copy(
            projectName = parentProj?.name ?: updated.projectName,
            updatedAt = System.currentTimeMillis()
        )
        val idx = projectsState.indexOfFirst { it.id == p.id }
        if (idx >= 0) projectsState[idx] = p else projectsState.add(0, p)
        if (parentProj != null) {
            val pIdx = surveyProjectsState.indexOfFirst { it.id == parentProj.id }
            if (pIdx >= 0) surveyProjectsState[pIdx] = parentProj.copy(updatedAt = p.updatedAt)
        }
        repo.save(p, parentProj?.locked == true)
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        scheduleContinuousBackup(p)
    }

    private fun createSurveyProject(rawName: String) {
        val cleanName = rawName.trim().ifBlank { "Dự án ${surveyProjectsState.size + 1}" }
        val now = System.currentTimeMillis()
        val sp = SurveyProject(name = cleanName, locked = false, createdAt = now, updatedAt = now)
        deletedProjectsMap.remove(sp.id)
        surveyProjectsState.add(0, sp)
        val firstDrawing = FloorPlanProject(
            projectId = sp.id,
            projectName = sp.name,
            name = "Mặt bằng 1",
            ceilingHeightMm = 3000,
            updatedAt = now
        )
        projectsState.add(0, firstDrawing)
        activeProjectIdState.value = firstDrawing.id
        selectedWallIdState.value = null
        selectedBeamIdState.value = null
        canvasModeState.value = CanvasInteractionMode.SKETCH
        prefs.edit().putString("active_project_id", firstDrawing.id).apply()
        repo.save(firstDrawing, projectLocked = false)
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        toastState.value = "ĐÃ TẠO DỰ ÁN: ${sp.name}"
        scheduleContinuousBackup(firstDrawing)
    }

    private fun renameSurveyProject(projId: String, rawName: String) {
        val cleanName = rawName.trim()
        if (cleanName.isBlank()) return
        val now = System.currentTimeMillis()
        val idx = surveyProjectsState.indexOfFirst { it.id == projId }
        if (idx < 0) return
        val updatedProj = surveyProjectsState[idx].copy(name = cleanName, updatedAt = now)
        surveyProjectsState[idx] = updatedProj
        for (i in projectsState.indices) {
            if (projectsState[i].projectId == projId) {
                val updatedDraw = projectsState[i].copy(projectName = cleanName, updatedAt = now)
                projectsState[i] = updatedDraw
                repo.save(updatedDraw, updatedProj.locked)
            }
        }
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        toastState.value = "ĐÃ ĐỔI TÊN DỰ ÁN: $cleanName"
        syncWorkspaceWithPc(silent = true)
    }

    private fun toggleSurveyProjectLock(projId: String) {
        val idx = surveyProjectsState.indexOfFirst { it.id == projId }
        if (idx < 0) return
        val now = System.currentTimeMillis()
        val toggled = surveyProjectsState[idx].copy(locked = !surveyProjectsState[idx].locked, updatedAt = now)
        surveyProjectsState[idx] = toggled
        for (i in projectsState.indices) {
            if (projectsState[i].projectId == projId) {
                repo.save(projectsState[i], toggled.locked)
            }
        }
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        toastState.value = if (toggled.locked) "🔒 ĐÃ KHÓA DỰ ÁN '${toggled.name}' (CHỐNG XÓA)"
        else "🔓 ĐÃ MỞ KHÓA DỰ ÁN '${toggled.name}'"
        syncWorkspaceWithPc(silent = true)
    }

    private fun deleteSurveyProject(projId: String) {
        val proj = surveyProjectsState.find { it.id == projId } ?: return
        if (proj.locked) {
            toastState.value = "🔒 DỰ ÁN '${proj.name}' ĐANG KHÓA — MỞ KHÓA TRƯỚC KHI XÓA!"
            return
        }
        val children = projectsState.filter { it.projectId == projId }
        if (children.any { it.locked }) {
            toastState.value = "🔒 CÓ BẢN VẼ ĐANG KHÓA TRONG '${proj.name}' — MỞ KHÓA TRƯỚC!"
            return
        }
        if (surveyProjectsState.size <= 1) {
            toastState.value = "CẦN GIỮ LẠI ÍT NHẤT 1 DỰ ÁN"
            return
        }
        val now = System.currentTimeMillis()
        children.forEach { d ->
            repo.delete(d.id)
            deletedDrawingsMap[d.id] = now
        }
        deletedProjectsMap[projId] = now
        projectsState.removeAll { it.projectId == projId }
        surveyProjectsState.removeAll { it.id == projId }

        if (projectsState.isEmpty()) {
            val fallbackProj = surveyProjectsState.first()
            val fallbackDraw = FloorPlanProject(
                projectId = fallbackProj.id,
                projectName = fallbackProj.name,
                name = "Mặt bằng 1"
            )
            projectsState.add(fallbackDraw)
            repo.save(fallbackDraw, fallbackProj.locked)
        }
        if (projectsState.none { it.id == activeProjectIdState.value }) {
            activeProjectIdState.value = projectsState.first().id
            selectedWallIdState.value = null
            selectedBeamIdState.value = null
            prefs.edit().putString("active_project_id", activeProjectIdState.value).apply()
        }
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        toastState.value = "ĐÃ XÓA DỰ ÁN '${proj.name}'"
        syncWorkspaceWithPc(silent = true)
    }

    private fun createDrawingInProject(projId: String, rawName: String) {
        val parent = surveyProjectsState.find { it.id == projId } ?: activeSurveyProject()
        val siblings = projectsState.count { it.projectId == parent.id }
        val cleanName = rawName.trim().ifBlank { "Mặt bằng ${siblings + 1}" }
        val now = System.currentTimeMillis()
        val np = FloorPlanProject(
            projectId = parent.id,
            projectName = parent.name,
            name = cleanName,
            ceilingHeightMm = 3000,
            updatedAt = now
        )
        deletedDrawingsMap.remove(np.id)
        repo.save(np, parent.locked)
        projectsState.add(0, np)
        val pIdx = surveyProjectsState.indexOfFirst { it.id == parent.id }
        if (pIdx >= 0) surveyProjectsState[pIdx] = parent.copy(updatedAt = now)
        activeProjectIdState.value = np.id
        selectedWallIdState.value = null
        selectedBeamIdState.value = null
        canvasModeState.value = CanvasInteractionMode.SKETCH
        prefs.edit().putString("active_project_id", np.id).apply()
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        fitTriggerState.value = fitTriggerState.value + 1
        toastState.value = "BẢN VẼ MỚI: ${parent.name} › ${np.name}"
        scheduleContinuousBackup(np)
    }

    private fun toggleDrawingLock(drawingId: String) {
        val idx = projectsState.indexOfFirst { it.id == drawingId }
        if (idx < 0) return
        val cur = projectsState[idx]
        val now = System.currentTimeMillis()
        val toggled = cur.copy(locked = !cur.locked, updatedAt = now)
        projectsState[idx] = toggled
        repo.save(toggled, isParentProjectLocked(toggled.projectId))
        toastState.value = if (toggled.locked) "🔒 ĐÃ KHÓA BẢN VẼ '${toggled.name}'"
        else "🔓 ĐÃ MỞ KHÓA BẢN VẼ '${toggled.name}'"
        syncWorkspaceWithPc(silent = true)
    }

    private fun deleteDrawing(drawingId: String) {
        val d = projectsState.find { it.id == drawingId } ?: return
        val parent = surveyProjectsState.find { it.id == d.projectId }
        if (parent?.locked == true) {
            toastState.value = "🔒 DỰ ÁN '${parent.name}' ĐANG KHÓA — KHÔNG THỂ XÓA BẢN VẼ!"
            return
        }
        if (d.locked) {
            toastState.value = "🔒 BẢN VẼ '${d.name}' ĐANG KHÓA — MỞ KHÓA TRƯỚC KHI XÓA!"
            return
        }
        if (projectsState.size <= 1) {
            toastState.value = "CẦN GIỮ LẠI ÍT NHẤT 1 BẢN VẼ"
            return
        }
        repo.delete(drawingId)
        deletedDrawingsMap[drawingId] = System.currentTimeMillis()
        projectsState.removeAll { it.id == drawingId }
        if (activeProjectIdState.value == drawingId) {
            val nextInProj = projectsState.firstOrNull { it.projectId == d.projectId } ?: projectsState.first()
            activeProjectIdState.value = nextInProj.id
            selectedWallIdState.value = null
            selectedBeamIdState.value = null
            prefs.edit().putString("active_project_id", nextInProj.id).apply()
        }
        repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
        toastState.value = "ĐÃ XÓA BẢN VẼ '${d.name}'"
        syncWorkspaceWithPc(silent = true)
    }

    private fun syncWorkspaceWithPc(silent: Boolean = false) {
        val host = pcHostState.value.trim()
        if (host.isEmpty()) {
            if (!silent) toastState.value = "VÀO TAB B1 BẤM [TÌM PC] ĐỂ KẾT NỐI SKETCHUP PC"
            return
        }
        mainScope.launch {
            if (!silent) cloudStatusState.value = "SYNC PC..."
            val merged = SketchUpLanClient.syncWorkspaceWithPc(
                hostPort = host,
                projects = surveyProjectsState.toList(),
                drawings = projectsState.toList(),
                deletedProjects = deletedProjectsMap.toMap(),
                deletedDrawings = deletedDrawingsMap.toMap()
            )
            if (merged != null && merged.projects.isNotEmpty()) {
                val safeDrawings = if (merged.drawings.isNotEmpty()) merged.drawings else listOf(
                    FloorPlanProject(
                        projectId = merged.projects.first().id,
                        projectName = merged.projects.first().name,
                        name = "Mặt bằng 1"
                    )
                )
                val safeSnap = merged.copy(drawings = safeDrawings)
                repo.replaceWorkspace(safeSnap)
                surveyProjectsState.clear()
                surveyProjectsState.addAll(safeSnap.projects)
                projectsState.clear()
                projectsState.addAll(safeSnap.drawings)
                deletedProjectsMap.clear()
                deletedProjectsMap.putAll(safeSnap.deletedProjects)
                deletedDrawingsMap.clear()
                deletedDrawingsMap.putAll(safeSnap.deletedDrawings)

                if (projectsState.none { it.id == activeProjectIdState.value }) {
                    activeProjectIdState.value = projectsState.first().id
                    selectedWallIdState.value = null
                    selectedBeamIdState.value = null
                    prefs.edit().putString("active_project_id", activeProjectIdState.value).apply()
                }
                val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                pcOnlineState.value = true
                cloudStatusState.value = "PC SYNC OK · $ts"
                if (!silent) {
                    toastState.value = "ĐỒNG BỘ OK: ${safeSnap.projects.size} DỰ ÁN · ${safeSnap.drawings.size} BẢN VẼ"
                }
            } else if (!silent) {
                toastState.value = "KHÔNG ĐỒNG BỘ ĐƯỢC PC ($host)"
            }
        }
    }

    private fun scheduleContinuousBackup(project: FloorPlanProject) {
        cloudStatusState.value = "SYNCING..."
        autoSyncJob?.cancel()
        autoSyncJob = mainScope.launch {
            delay(2000L)
            syncNowToDrive(activeProject(), silent = true)
        }
    }

    private fun syncNowToDrive(project: FloorPlanProject, silent: Boolean = false) {
        mainScope.launch {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val projLocked = isParentProjectLocked(project.projectId)
            val host = pcHostState.value.trim()
            var pcSynced = false
            if (host.isNotBlank()) {
                val merged = SketchUpLanClient.syncWorkspaceWithPc(
                    hostPort = host,
                    projects = surveyProjectsState.toList(),
                    drawings = projectsState.toList(),
                    deletedProjects = deletedProjectsMap.toMap(),
                    deletedDrawings = deletedDrawingsMap.toMap()
                )
                if (merged != null && merged.projects.isNotEmpty()) {
                    pcSynced = true
                    pcOnlineState.value = true
                    val safeDrawings = if (merged.drawings.isNotEmpty()) merged.drawings else projectsState.toList()
                    val safeSnap = merged.copy(drawings = safeDrawings)
                    repo.replaceWorkspace(safeSnap)
                    surveyProjectsState.clear()
                    surveyProjectsState.addAll(safeSnap.projects)
                    projectsState.clear()
                    projectsState.addAll(safeSnap.drawings)
                    deletedProjectsMap.clear()
                    deletedProjectsMap.putAll(safeSnap.deletedProjects)
                    deletedDrawingsMap.clear()
                    deletedDrawingsMap.putAll(safeSnap.deletedDrawings)
                }
            }

            val acc = googleAccountState.value
            if (acc.signedIn && acc.autoSyncEnabled) {
                cloudStatusState.value = "UPLOADING DRIVE..."
                val (ok, fileId, msg) = driveSync.syncProjectToDrive(project, projLocked)
                if (ok) {
                    if (fileId.isNotBlank() && fileId != project.driveFileId) {
                        val updated = project.copy(driveFileId = fileId)
                        val idx = projectsState.indexOfFirst { it.id == updated.id }
                        if (idx >= 0) projectsState[idx] = updated
                        repo.save(updated, projLocked)
                    }
                    cloudStatusState.value = if (pcSynced) "PC+DRIVE OK · $ts" else "DRIVE OK · $ts"
                    if (!silent) toastState.value = "DRIVE SAVED: ${project.projectName} › ${project.name}"
                    return@launch
                } else if (!silent) {
                    toastState.value = msg
                }
            }
            if (pcSynced) {
                cloudStatusState.value = "PC SYNC OK · $ts"
                if (!silent) toastState.value = "PC SYNC OK · $ts"
                return@launch
            }
            if (host.isNotBlank()) {
                val (ok, onGdrive) = SketchUpLanClient.backupPlanToPcDrive(host, project, projLocked)
                if (ok) {
                    cloudStatusState.value = if (onGdrive) "PC DRIVE OK · $ts" else "PC SAVED · $ts"
                    if (!silent) toastState.value = cloudStatusState.value
                    return@launch
                }
            }
            cloudStatusState.value = "SAVED LOCAL · $ts"
        }
    }

    private fun speakMmVietnamese(mm: Int) {
        voiceEngine.speak(
            mm = mm,
            style = voiceStyleState.value,
            withUnit = voiceUnitState.value,
            pcHost = pcHostState.value.trim()
        )
    }

    private fun onIncomingLaserMm(mm: Int) {
        lastMmState.value = mm
        if (voiceState.value) speakMmVietnamese(mm)
        val target = laserTargetState.value
        val cur = activeProject()
        when (target) {
            is LaserTarget.NewWall -> {
                addWallToProject(mm)
                val tag = if (drawLineModeState.value) "LINE" else "WALL"
                toastState.value = "$tag +${mm}MM (${String.format(Locale.US, "%.3f", mm / 1000.0)}M)"
            }
            is LaserTarget.CeilingCT -> {
                mutateActiveProject(cur.copy(ceilingHeightMm = mm))
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "CT = ${mm}MM"
            }
            is LaserTarget.WallLength -> {
                applyBoldrWallMeasure(target.wallId, mm, fromLaser = true)
            }
            is LaserTarget.BeamCD -> {
                updateBeam(target.beamId) { it.copy(bottomHeightMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "BEAM CD = ${mm}MM"
            }
            is LaserTarget.BeamWidth -> {
                updateBeam(target.beamId) { it.copy(widthMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "BEAM W = ${mm}MM"
            }
            is LaserTarget.BeamLength -> {
                updateBeam(target.beamId) { it.copy(lengthMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "BEAM L = ${mm}MM"
            }
            is LaserTarget.OpeningCB -> {
                updateOpening(target.wallId, target.opId) { it.copy(sillMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "WINDOW CB = ${mm}MM"
            }
            is LaserTarget.OpeningCC -> {
                updateOpening(target.wallId, target.opId) { it.copy(heightMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "OPENING CC = ${mm}MM"
            }
            is LaserTarget.OpeningWidth -> {
                updateOpening(target.wallId, target.opId) { it.copy(widthMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "OPENING W = ${mm}MM"
            }
            is LaserTarget.OpeningOffset -> {
                updateOpening(target.wallId, target.opId) { it.copy(offsetMm = mm) }
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "OFFSET = ${mm}MM"
            }
            is LaserTarget.TriangulateA -> {
                triAState.value = mm.toString()
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "CẠNH A = ${mm}MM"
            }
            is LaserTarget.TriangulateB -> {
                triBState.value = mm.toString()
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "CẠNH B = ${mm}MM"
            }
            is LaserTarget.TriangulateDiag -> {
                triDiagState.value = mm.toString()
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "ĐƯỜNG CHÉO C = ${mm}MM"
            }
        }
        val host = pcHostState.value.trim()
        if (pushSingleToPcState.value && host.isNotBlank()) {
            mainScope.launch { SketchUpLanClient.pushMeasurement(host, mm, target.hint, autoType = true) }
        }
    }

    private fun applyBoldrWallMeasure(wallId: String, mm: Int, fromLaser: Boolean) {
        val cur = activeProject()
        val wasUnmeasuredDraft = cur.walls.none { it.isMeasured } && cur.walls.size >= 2
        val updated = cur.withBoldrWallLength(
            wallId = wallId,
            newLenMm = mm,
            autoScaleFirst = boldrAutoScaleState.value,
            keepOrtho = boldrKeepOrthoState.value,
            flipAnchor = flipEdgeAnchorState.value
        )
        mutateActiveProject(updated)
        if (wasUnmeasuredDraft && boldrAutoScaleState.value) {
            fitTriggerState.value = fitTriggerState.value + 1
        }
        val doneCnt = updated.measuredWallCount()
        val totalCnt = updated.walls.size
        val nextId = if (boldrAutoAdvanceState.value) updated.findNextUnmeasuredWallId(wallId) else null
        if (nextId != null) {
            selectedWallIdState.value = nextId
            flipEdgeAnchorState.value = false
            laserTargetState.value = LaserTarget.WallLength(nextId)
            val nextIdx = updated.walls.indexOfFirst { it.id == nextId } + 1
            val scaleTag = if (wasUnmeasuredDraft && boldrAutoScaleState.value) "SCALE + " else ""
            toastState.value = "✓ ${scaleTag}${mm}MM ($doneCnt/$totalCnt) → CHỌN W$nextIdx"
        } else {
            if (doneCnt == totalCnt && totalCnt > 0) {
                selectedWallIdState.value = null
                laserTargetState.value = LaserTarget.NewWall
                toastState.value = "✓ XONG $doneCnt/$totalCnt CẠNH · DT ${String.format(Locale.US, "%.2f", updated.computeAreaSqm())}M²!"
            } else {
                selectedWallIdState.value = wallId
                laserTargetState.value = LaserTarget.WallLength(wallId)
                toastState.value = "✓ CẠNH = ${mm}MM ($doneCnt/$totalCnt)"
            }
        }
    }

    private fun handleSketchTapWorld(wx: Float, wy: Float, closedLoop: Boolean) {
        val cur = activeProject()
        val isLine = drawLineModeState.value
        val walls = cur.walls
        val lastEnd: Offset? = if (walls.isNotEmpty()) {
            val last = walls.last()
            var first = last
            for (i in walls.size - 2 downTo 0) {
                val prev = walls[i]
                if (hypot((first.x1 - prev.x2).toDouble(), (first.y1 - prev.y2).toDouble()) < 30.0) {
                    first = prev
                } else break
            }
            val alreadyClosed = walls.size >= 3 &&
                hypot((first.x1 - last.x2).toDouble(), (first.y1 - last.y2).toDouble()) < 30.0
            if (alreadyClosed) sketchAnchorPinState.value else Offset(last.x2, last.y2)
        } else {
            sketchAnchorPinState.value
        }

        if (lastEnd == null) {
            sketchAnchorPinState.value = Offset(wx, wy)
            toastState.value = "ĐÃ ĐẶT GÓC ĐẦU — CHẠM GÓC TIẾP THEO ĐỂ VẼ CẠNH"
            return
        }

        val segLen = hypot((wx - lastEnd.x).toDouble(), (wy - lastEnd.y).toDouble())
        if (segLen < 80.0) return
        val newWall = WallSegment(
            x1 = lastEnd.x,
            y1 = lastEnd.y,
            x2 = wx,
            y2 = wy,
            thicknessMm = if (isLine) 0 else 110,
            isLineOnly = isLine,
            isMeasured = false,
            constraint = detectWallConstraint(lastEnd.x, lastEnd.y, wx, wy)
        )
        val updated = cur.copy(walls = cur.walls + newWall)
        mutateActiveProject(updated)
        sketchAnchorPinState.value = null

        if (closedLoop) {
            canvasModeState.value = CanvasInteractionMode.ASSIGN
            val firstWall = updated.walls.firstOrNull { !it.isMeasured } ?: updated.walls.firstOrNull()
            selectedWallIdState.value = firstWall?.id
            selectedBeamIdState.value = null
            flipEdgeAnchorState.value = false
            laserTargetState.value = if (firstWall != null) LaserTarget.WallLength(firstWall.id) else LaserTarget.NewWall
            fitTriggerState.value = fitTriggerState.value + 1
            toastState.value = "KHÉP KÍN PHÒNG (${updated.walls.size} CẠNH) → BẤM THƯỚC ĐO W1!"
        } else {
            val cTag = if (newWall.constraint.isNotEmpty()) "[${newWall.constraint}] " else ""
            toastState.value = "PHÁC ${cTag}W${updated.walls.size} (~${newWall.lengthMm}MM) · CHẠM GÓC KẾ HOẶC ◎ KHÉP KÍN"
        }
    }

    private fun applyDraftPreset(kind: String) {
        val cur = activeProject()
        val isLine = drawLineModeState.value
        val updated = when (kind) {
            "L" -> cur.withDraftLShape(isLineOnly = isLine)
            else -> cur.withDraftRectangle(4000f, 3000f, isLineOnly = isLine)
        }
        mutateActiveProject(updated)
        sketchAnchorPinState.value = null
        canvasModeState.value = CanvasInteractionMode.ASSIGN
        val firstId = updated.walls.firstOrNull()?.id
        selectedWallIdState.value = firstId
        selectedBeamIdState.value = null
        flipEdgeAnchorState.value = false
        laserTargetState.value = if (firstId != null) LaserTarget.WallLength(firstId) else LaserTarget.NewWall
        fitTriggerState.value = fitTriggerState.value + 1
        toastState.value = "ĐÃ TẠO PHÁC THẢO ${if (kind == "L") "CHỮ L" else "HCN"} → BẤM THƯỚC ĐO W1!"
    }

    private fun clearDraftWalls() {
        val cur = activeProject()
        mutateActiveProject(cur.copy(walls = emptyList(), beams = emptyList()))
        selectedWallIdState.value = null
        selectedBeamIdState.value = null
        sketchAnchorPinState.value = null
        laserTargetState.value = LaserTarget.NewWall
        canvasModeState.value = CanvasInteractionMode.SKETCH
        toastState.value = "ĐÃ XÓA BẢN PHÁC — CHẠM LƯỚI ĐỂ VẼ MỚI"
    }

    private fun addWallToProject(lengthMm: Int) {
        if (lengthMm < 20) return
        val cur = activeProject()
        val isLine = drawLineModeState.value
        val startX = cur.walls.lastOrNull()?.x2 ?: 0f
        val startY = cur.walls.lastOrNull()?.y2 ?: 0f
        val rad = Math.toRadians(nextAngleDegState.value.toDouble())
        val x2 = (startX + cos(rad) * lengthMm).toFloat()
        val y2 = (startY + sin(rad) * lengthMm).toFloat()
        val newWall = WallSegment(
            x1 = startX,
            y1 = startY,
            x2 = x2,
            y2 = y2,
            thicknessMm = if (isLine) 0 else 110,
            isLineOnly = isLine,
            isMeasured = true,
            constraint = detectWallConstraint(startX, startY, x2, y2)
        )
        mutateActiveProject(cur.copy(walls = cur.walls + newWall))
        selectedWallIdState.value = newWall.id
        selectedBeamIdState.value = null
    }

    private fun closeFloorPlanPolygon() {
        val cur = activeProject()
        val isLine = drawLineModeState.value
        val candidates = if (isLine) cur.walls.filter { it.isLineOnly } else cur.walls.filter { !it.isLineOnly }
        if (candidates.size < 2) {
            toastState.value = if (isLine) "CẦN ÍT NHẤT 2 NÉT LINE" else "CẦN ÍT NHẤT 2 NÉT TƯỜNG"
            return
        }
        val last = candidates.last()
        var chainStart = last
        for (i in candidates.size - 2 downTo 0) {
            val prev = candidates[i]
            if (hypot((chainStart.x1 - prev.x2).toDouble(), (chainStart.y1 - prev.y2).toDouble()) < 20.0) {
                chainStart = prev
            } else break
        }
        if (hypot((chainStart.x1 - last.x2).toDouble(), (chainStart.y1 - last.y2).toDouble()) < 20.0) {
            toastState.value = "MẶT BẰNG ĐÃ KHÉP KÍN"
            return
        }
        val closing = WallSegment(
            x1 = last.x2,
            y1 = last.y2,
            x2 = chainStart.x1,
            y2 = chainStart.y1,
            thicknessMm = if (isLine) 0 else 110,
            isLineOnly = isLine,
            isMeasured = false,
            constraint = detectWallConstraint(last.x2, last.y2, chainStart.x1, chainStart.y1)
        )
        val updated = cur.copy(walls = cur.walls + closing)
        mutateActiveProject(updated)
        if (canvasModeState.value == CanvasInteractionMode.SKETCH) {
            canvasModeState.value = CanvasInteractionMode.ASSIGN
            val firstW = updated.walls.firstOrNull { !it.isMeasured } ?: updated.walls.firstOrNull()
            selectedWallIdState.value = firstW?.id
            laserTargetState.value = if (firstW != null) LaserTarget.WallLength(firstW.id) else LaserTarget.NewWall
            fitTriggerState.value = fitTriggerState.value + 1
            toastState.value = "KHÉP KÍN PHÒNG → BẤM THƯỚC ĐO CẠNH W1!"
        } else {
            toastState.value = "CLOSED +${closing.lengthMm}MM"
        }
    }

    private fun undoLastWall() {
        val cur = activeProject()
        if (cur.walls.isEmpty()) return
        val removed = cur.walls.last()
        mutateActiveProject(cur.copy(walls = cur.walls.dropLast(1)))
        if (selectedWallIdState.value == removed.id) selectedWallIdState.value = null
    }

    private fun addBeamToProject() {
        val cur = activeProject()
        val cx = if (cur.walls.isEmpty()) 1500f else cur.walls.map { (it.x1 + it.x2) / 2f }.average().toFloat()
        val cy = if (cur.walls.isEmpty()) 1500f else cur.walls.map { (it.y1 + it.y2) / 2f }.average().toFloat()
        val beam = BeamElement(
            cx = cx, cy = cy, lengthMm = 3000, widthMm = 220,
            bottomHeightMm = (cur.ceilingHeightMm - 400).coerceAtLeast(2000), angleDeg = 0f
        )
        mutateActiveProject(cur.copy(beams = cur.beams + beam))
        selectedWallIdState.value = null
        selectedBeamIdState.value = beam.id
        toastState.value = "BEAM ADDED — KÉO ĐỂ DI CHUYỂN · XOAY BÊN DƯỚI"
    }

    private fun updateBeam(beamId: String, fn: (BeamElement) -> BeamElement) {
        val cur = activeProject()
        mutateActiveProject(cur.copy(beams = cur.beams.map { if (it.id == beamId) fn(it) else it }))
    }

    private fun updateOpening(wallId: String, opId: String, fn: (WallOpening) -> WallOpening) {
        val cur = activeProject()
        mutateActiveProject(cur.copy(walls = cur.walls.map { w ->
            if (w.id == wallId) w.copy(openings = w.openings.map { if (it.id == opId) fn(it) else it }) else w
        }))
    }

    private fun discoverPc() {
        mainScope.launch {
            pcStatusState.value = "DISCOVERING PC..."
            val found = SketchUpLanClient.discoverPc()
            if (found != null) {
                val hp = "${found.ip}:${found.port}"
                pcHostState.value = hp
                prefs.edit().putString("pc_host", hp).apply()
                val (ok, msg) = SketchUpLanClient.pingPc(hp)
                pcOnlineState.value = ok
                pcStatusState.value = msg
                toastState.value = "FOUND PC: $hp"
                if (ok) syncWorkspaceWithPc(silent = true)
            } else {
                pcOnlineState.value = false
                pcStatusState.value = "KHÔNG TÌM THẤY — MỞ PLUGIN SIn TRONG SKETCHUP"
            }
        }
    }

    private fun pingPc() {
        mainScope.launch {
            val hp = pcHostState.value.trim()
            if (hp.isEmpty()) return@launch
            val (ok, msg) = SketchUpLanClient.pingPc(hp)
            pcOnlineState.value = ok
            pcStatusState.value = msg
            if (ok) syncWorkspaceWithPc(silent = true)
        }
    }

    private fun pushCurrentPlanToSketchUp(mode: String = "3d") {
        val host = pcHostState.value.trim()
        if (host.isEmpty()) {
            toastState.value = "VÀO TAB B1 BẤM [TÌM PC] TRƯỚC"
            return
        }
        val p = activeProject()
        val label = mode.uppercase()
        mainScope.launch {
            toastState.value = "PUSHING $label TO SKETCHUP..."
            val ok = SketchUpLanClient.pushFloorPlan(host, p, mode)
            toastState.value = if (ok) "SKETCHUP $label BUILT: ${p.name}" else "ERR PUSH SKETCHUP ($host)"
        }
    }

    private fun handleExport(format: String, shareToOtherApps: Boolean) {
        val p = activeProject()
        val safeName = p.name.replace(Regex("[\\\\/:*?\"<>|]+"), "_").ifBlank { "SIn_Plan" }
        val (ext, mime, content) = when (format) {
            "rb3d", "rb" -> Triple("_3D.rb", "text/plain", FloorPlanExporters.generateSketchUpRuby(p, "3d"))
            "rb2d" -> Triple("_2D.rb", "text/plain", FloorPlanExporters.generateSketchUpRuby(p, "2d"))
            "dxf" -> Triple(".dxf", "application/dxf", FloorPlanExporters.generateDxf(p))
            "csv" -> Triple(".csv", "text/csv", FloorPlanExporters.generateCsv(p))
            else -> Triple(".sin.json", "application/json", p.toJson().toString(2))
        }
        val filename = "${safeName}${ext}"
        if (shareToOtherApps) {
            try {
                val exportDir = File(cacheDir, "exports").apply { mkdirs() }
                val outFile = File(exportDir, filename)
                outFile.writeText(content, Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_SUBJECT, "SIn — ${p.name}")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Gửi $filename"))
            } catch (e: Exception) {
                toastState.value = "ERR SHARE: ${e.message}"
            }
        } else {
            pendingExportContent = content
            pendingExportFilename = filename
            saveDocLauncher.launch(filename)
        }
    }

    private fun performGoogleSignIn(scriptUrl: String, email: String, password: String) {
        mainScope.launch {
            toastState.value = "ĐANG KẾT NỐI GOOGLE DRIVE..."
            val (ok, msg) = driveSync.signInWithAppsScript(scriptUrl, email, password)
            googleAccountState.value = driveSync.loadAccountState()
            toastState.value = msg
            if (ok) {
                syncNowToDrive(activeProject())
                loadDriveFiles()
            }
        }
    }

    private fun loadDriveFiles() {
        mainScope.launch {
            val files = driveSync.listDriveProjects()
            driveFilesState.clear()
            driveFilesState.addAll(files)
            toastState.value = "DRIVE: ${files.size} FILES"
        }
    }

    private fun restoreFromDrive(fileId: String) {
        mainScope.launch {
            val loaded = driveSync.downloadDriveProject(fileId)
            if (loaded != null) {
                if (surveyProjectsState.none { it.id == loaded.projectId }) {
                    val np = SurveyProject(
                        id = loaded.projectId,
                        name = loaded.projectName.ifBlank { DEFAULT_SURVEY_PROJECT_NAME },
                        locked = false,
                        createdAt = loaded.updatedAt,
                        updatedAt = loaded.updatedAt
                    )
                    surveyProjectsState.add(0, np)
                    deletedProjectsMap.remove(np.id)
                }
                deletedDrawingsMap.remove(loaded.id)
                repo.save(loaded, isParentProjectLocked(loaded.projectId))
                val idx = projectsState.indexOfFirst { it.id == loaded.id }
                if (idx >= 0) projectsState[idx] = loaded else projectsState.add(0, loaded)
                activeProjectIdState.value = loaded.id
                repo.saveIndex(surveyProjectsState.toList(), deletedProjectsMap, deletedDrawingsMap)
                fitTriggerState.value = fitTriggerState.value + 1
                toastState.value = "RESTORED: ${loaded.projectName} › ${loaded.name}"
                syncWorkspaceWithPc(silent = true)
            } else {
                toastState.value = "ERR DOWNLOAD DRIVE"
            }
        }
    }

    private fun checkGitHubUpdate(silent: Boolean) {
        mainScope.launch {
            val repo = githubRepoState.value.trim().ifBlank { GitHubUpdater.DEFAULT_REPO }
            if (!silent) updateStatusState.value = "ĐANG KIỂM TRA GITHUB ($repo)..."
            val info = GitHubUpdater.checkLatestRelease(repo, BuildConfig.VERSION_NAME)
            updateInfoState.value = info
            if (!info.ok) {
                if (!silent) updateStatusState.value = "[!] ${info.error}"
            } else if (info.hasUpdate) {
                updateStatusState.value = "[NEW] v${info.latestVersion} (${info.assetName})"
                if (!silent) toastState.value = "CÓ BẢN CẬP NHẬT MỚI v${info.latestVersion}!"
            } else {
                if (!silent) updateStatusState.value = "[x] ĐANG Ở BẢN MỚI NHẤT (v${info.currentVersion})"
            }
        }
    }

    private fun installGitHubUpdate() {
        val info = updateInfoState.value ?: return
        if (info.downloadUrl.isBlank()) return
        mainScope.launch {
            updateProgressState.value = 0
            updateStatusState.value = "ĐANG TẢI ${info.assetName}..."
            val (ok, msg) = GitHubUpdater.downloadAndInstallApk(
                context = this@MainActivity,
                downloadUrl = info.downloadUrl,
                fileName = info.assetName
            ) { pct ->
                updateProgressState.value = pct
                updateStatusState.value = "ĐANG TẢI TỪ GITHUB... $pct%"
            }
            updateProgressState.value = -1
            updateStatusState.value = if (ok) "[x] $msg" else "[!] $msg"
            toastState.value = msg
        }
    }
}

@Composable
private fun rememberPhoneClockAndBattery(): Triple<String, Int, Boolean> {
    val context = LocalContext.current
    val fmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    fun readBattery(intent: Intent?): Pair<Int, Boolean> {
        if (intent == null) return Pair(100, false)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) ((level * 100f) / scale).roundToInt().coerceIn(0, 100) else 100
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return Pair(pct, charging)
    }

    val initBat = remember {
        val sticky = try { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }
        readBattery(sticky)
    }
    var timeStr by remember { mutableStateOf(fmt.format(Date())) }
    var pct by remember { mutableStateOf(initBat.first) }
    var charging by remember { mutableStateOf(initBat.second) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val (p, c) = readBattery(intent)
                        pct = p
                        charging = c
                    }
                    Intent.ACTION_TIME_TICK,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED -> {
                        timeStr = fmt.format(Date())
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
        } catch (_: Exception) {}
        onDispose {
            try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
    }
    return Triple(timeStr, pct, charging)
}

@Composable
private fun SInWireLogo(p: SInPalette, modifier: Modifier = Modifier, sizeDp: Dp = 22.dp) {
    Canvas(modifier = modifier.size(sizeDp)) {
        val w = size.width; val h = size.height
        fun pt(x: Float, y: Float) = Offset(x * w / 100f, y * h / 100f)
        val struts = listOf(
            pt(45f, 12f) to pt(15f, 50f), pt(15f, 50f) to pt(24f, 86f),
            pt(24f, 86f) to pt(72f, 84f), pt(72f, 84f) to pt(90f, 60f),
            pt(72f, 84f) to pt(70f, 22f), pt(15f, 50f) to pt(70f, 22f)
        )
        struts.forEach { (a, b) -> drawLine(p.inkMuted.copy(alpha = 0.6f), a, b, strokeWidth = 1.4f) }
        val poly = Path().apply {
            moveTo(pt(45f, 12f).x, pt(45f, 12f).y)
            lineTo(pt(70f, 22f).x, pt(70f, 22f).y)
            lineTo(pt(90f, 60f).x, pt(90f, 60f).y)
            lineTo(pt(24f, 86f).x, pt(24f, 86f).y)
            close()
        }
        drawPath(poly, p.ink, style = Stroke(width = 2.8f, cap = StrokeCap.Butt))
        drawCircle(p.laserAccent, radius = 3.8f, center = pt(45f, 12f))
        drawCircle(p.ink, radius = 2.8f, center = pt(70f, 22f))
        drawCircle(p.ink, radius = 2.8f, center = pt(90f, 60f))
        drawCircle(p.ink, radius = 3.0f, center = pt(24f, 86f))
    }
}

@Composable
private fun SInAppRoot(
    palette: SInPalette,
    project: FloorPlanProject,
    activeSurveyProject: SurveyProject,
    surveyProjects: List<SurveyProject>,
    allProjects: List<FloorPlanProject>,
    selectedWallId: String?,
    selectedBeamId: String?,
    laserTarget: LaserTarget,
    nextAngleDeg: Float,
    drawLineMode: Boolean,
    snapOrtho: Boolean,
    canvasMode: CanvasInteractionMode,
    sketchAnchorPin: Offset?,
    boldrAutoScale: Boolean,
    boldrKeepOrtho: Boolean,
    boldrAutoAdvance: Boolean,
    flipEdgeAnchor: Boolean,
    fitTrigger: Int,
    bleConnected: Boolean,
    bleDeviceName: String,
    bleStatus: String,
    bleScanning: Boolean,
    scannedDevices: List<ScannedLaserDevice>,
    showAllBle: Boolean,
    totalBleSeen: Int,
    lastMm: Int?,
    liveMm: Int?,
    continuousMode: Boolean,
    singleShotBusy: Boolean,
    laserOn: Boolean,
    toastMsg: String,
    cloudStatus: String,
    voiceEnabled: Boolean,
    voiceStyle: String,
    voiceUnit: Boolean,
    basisMode: String,
    rawStatusHex: String,
    showAngleDialog: Boolean,
    triA: String,
    triB: String,
    triDiag: String,
    pcHost: String,
    pushSingleToPc: Boolean,
    pcOnline: Boolean,
    pcStatus: String,
    googleAccount: GoogleAccountState,
    driveFiles: List<DriveFileSummary>,
    githubRepo: String,
    updateInfo: GitHubReleaseInfo?,
    updateStatus: String,
    updateProgress: Int,
    onThemeChange: (SInThemeMode) -> Unit,
    onSelectWall: (String?) -> Unit,
    onSelectBeam: (String?) -> Unit,
    onSetCanvasMode: (CanvasInteractionMode) -> Unit,
    onSketchTapWorld: (Float, Float, Boolean) -> Unit,
    onCreateDraftPreset: (String) -> Unit,
    onClearDraftWalls: () -> Unit,
    onToggleBoldrAutoScale: () -> Unit,
    onToggleBoldrKeepOrtho: () -> Unit,
    onToggleBoldrAutoAdvance: () -> Unit,
    onFlipEdgeAnchor: () -> Unit,
    onApplyManualWallLength: (String, Int) -> Unit,
    onSelectNextUnmeasured: () -> Unit,
    onSetLaserTarget: (LaserTarget) -> Unit,
    onSetNextAngle: (Float) -> Unit,
    onSetDrawLineMode: (Boolean) -> Unit,
    onToggleSnapOrtho: () -> Unit,
    onAddWallMm: (Int) -> Unit,
    onClosePolygon: () -> Unit,
    onUndoWall: () -> Unit,
    onUpdateProject: (FloorPlanProject) -> Unit,
    onAddBeam: () -> Unit,
    onMoveBeam: (String, Float, Float) -> Unit,
    onSwitchProject: (String) -> Unit,
    onCreateSurveyProject: (String) -> Unit,
    onRenameSurveyProject: (String, String) -> Unit,
    onToggleSurveyProjectLock: (String) -> Unit,
    onDeleteSurveyProject: (String) -> Unit,
    onCreateDrawingInProject: (String, String) -> Unit,
    onToggleDrawingLock: (String) -> Unit,
    onDeleteDrawing: (String) -> Unit,
    onSyncWorkspaceWithPc: () -> Unit,
    onTriggerFit: () -> Unit,
    onScanBle: () -> Unit,
    onToggleShowAllBle: () -> Unit,
    onOpenBleAppSettings: () -> Unit,
    onConnectBle: (String) -> Unit,
    onReconnectBle: () -> Unit,
    onDisconnectBle: () -> Unit,
    onTriggerMeasure: () -> Unit,
    onToggleContinuous: () -> Unit,
    onTakeLive: () -> Unit,
    onLaserOn: () -> Unit,
    onLaserOff: () -> Unit,
    onToggleVoice: (Boolean) -> Unit,
    onToggleVoiceUnit: (Boolean) -> Unit,
    onSetVoiceStyle: (String) -> Unit,
    onTestVoice: () -> Unit,
    onToggleBasisInvert: () -> Unit,
    onQueryState: () -> Unit,
    onOpenAngleDialog: () -> Unit,
    onDismissAngleDialog: () -> Unit,
    onTriValuesChange: (String, String, String) -> Unit,
    onApplyTriAngle: (Float, Int?) -> Unit,
    onPcHostChange: (String) -> Unit,
    onPushSingleToggle: (Boolean) -> Unit,
    onDiscoverPc: () -> Unit,
    onPingPc: () -> Unit,
    onPushPlanToSketchUp: (String) -> Unit,
    onExportAction: (String, Boolean) -> Unit,
    onGoogleSignIn: (String, String, String) -> Unit,
    onGoogleSignOut: () -> Unit,
    onToggleAutoSync: (Boolean) -> Unit,
    onSyncDriveNow: () -> Unit,
    onLoadDriveList: () -> Unit,
    onRestoreDriveFile: (String) -> Unit,
    onGithubRepoChange: (String) -> Unit,
    onCheckGitHubUpdate: () -> Unit,
    onInstallGitHubUpdate: () -> Unit
) {
    var activeTab by remember { mutableStateOf(0) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showCtDialog by remember { mutableStateOf(false) }
    var canvasFullscreen by remember { mutableStateOf(false) }

    val cfg = LocalConfiguration.current
    val isLandscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE || cfg.screenWidthDp > cfg.screenHeightDp + 80

    LaunchedEffect(activeTab) {
        if (activeTab != 0) canvasFullscreen = false
    }
    LaunchedEffect(isLandscape, canvasFullscreen) {
        onTriggerFit()
    }

    val view = LocalView.current
    SideEffect {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            view.isForceDarkAllowed = false
            view.rootView?.isForceDarkAllowed = false
        }
        val actWindow = (view.context as? Activity)?.window
        if (actWindow != null) {
            val isLight = palette.mode == SInThemeMode.LIGHT
            @Suppress("DEPRECATION")
            actWindow.statusBarColor = android.graphics.Color.TRANSPARENT
            @Suppress("DEPRECATION")
            actWindow.navigationBarColor = palette.bg.toArgb()
            WindowCompat.getInsetsController(actWindow, view).apply {
                isAppearanceLightStatusBars = isLight
                isAppearanceLightNavigationBars = isLight
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.statusBars())
            }
        }
    }

    val (phoneTime, batteryPct, isCharging) = rememberPhoneClockAndBattery()

    val colorScheme = remember(palette.mode) {
        if (palette.mode == SInThemeMode.LIGHT) {
            lightColorScheme(
                primary = palette.activeFill,
                onPrimary = palette.activeInk,
                background = palette.bg,
                onBackground = palette.ink,
                surface = palette.surface,
                onSurface = palette.ink
            )
        } else {
            darkColorScheme(
                primary = palette.activeFill,
                onPrimary = palette.activeInk,
                background = palette.bg,
                onBackground = palette.ink,
                surface = palette.surface,
                onSurface = palette.ink
            )
        }
    }

    val isCurLocked = project.locked || activeSurveyProject.locked
    val subtleStatusGray = when (palette.mode) {
        SInThemeMode.LIGHT -> Color(0xFF9E9E96)
        SInThemeMode.DARK -> Color(0xFF7A7E85)
        SInThemeMode.BLUEPRINT -> Color(0xFF93B3DE)
    }

    MaterialTheme(colorScheme = colorScheme) {
    Surface(modifier = Modifier.fillMaxSize(), color = palette.bg, contentColor = palette.ink) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
        ) {
            // === ULTRA-COMPACT SINGLE-ROW SWISS MASTHEAD (Status bar hidden, mini clock/battery beside logo!) ===
            if (!(activeTab == 0 && canvasFullscreen)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.bg)
                        .padding(horizontal = 10.dp, vertical = if (isLandscape) 3.dp else 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f).clickable { showRenameDialog = true }
                    ) {
                        SInWireLogo(palette, sizeDp = 19.dp)
                        Spacer(Modifier.width(4.dp))
                        Text("SIn", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        Text(".", color = palette.laserAccent, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp)
                        Spacer(Modifier.width(5.dp))
                        Column(
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                            horizontalAlignment = Alignment.Start
                        ) {
                            Text(
                                text = phoneTime,
                                color = subtleStatusGray,
                                fontSize = 8.sp,
                                lineHeight = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                            Text(
                                text = if (isCharging) "⚡${batteryPct}%" else "${batteryPct}%",
                                color = subtleStatusGray,
                                fontSize = 8.sp,
                                lineHeight = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${if (isCurLocked) "🔒" else ""}${activeSurveyProject.name} › ${project.name}",
                            color = palette.inkMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                        MicroCompactTag(
                            text = if (bleConnected) "[x]BLE" else "[ ]BLE",
                            active = bleConnected,
                            p = palette
                        ) { activeTab = 1 }
                        if (bleConnected) {
                            val bTxt = when (basisMode) {
                                "rear" -> "ĐUÔI⇥"
                                "front" -> "⇤ĐẦU"
                                else -> "MỐC"
                            }
                            MicroCompactTag(bTxt, basisMode == "rear", palette) { onToggleBasisInvert() }
                        }
                        // Single-tap 3-mode theme cycler (Trắng / Dark / Xanh KT)
                        MicroCompactTag(palette.mode.shortTag, false, palette) {
                            val modes = SInThemeMode.values()
                            val next = modes[(palette.mode.ordinal + 1) % modes.size]
                            onThemeChange(next)
                        }
                        if (updateInfo?.hasUpdate == true) {
                            MicroCompactTag("UPD", true, palette, accentActive = true) { activeTab = 2 }
                        }
                        MicroCompactTag("XUẤT", true, palette) { showExportDialog = true }
                        if (activeTab == 0) {
                            MicroCompactTag("⛶", false, palette) { canvasFullscreen = true }
                        }
                    }
                }
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(palette.borderStrong))
            }

            // === MAIN VIEWPORT (Landscape Split vs Portrait Maximized) ===
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (activeTab == 0) {
                    FloorPlanTab(
                        p = palette,
                        project = project,
                        isLandscape = isLandscape,
                        canvasFullscreen = canvasFullscreen,
                        activeTab = activeTab,
                        selectedWallId = selectedWallId,
                        selectedBeamId = selectedBeamId,
                        laserTarget = laserTarget,
                        nextAngleDeg = nextAngleDeg,
                        drawLineMode = drawLineMode,
                        snapOrtho = snapOrtho,
                        canvasMode = canvasMode,
                        sketchAnchorPin = sketchAnchorPin,
                        boldrAutoScale = boldrAutoScale,
                        boldrKeepOrtho = boldrKeepOrtho,
                        boldrAutoAdvance = boldrAutoAdvance,
                        flipEdgeAnchor = flipEdgeAnchor,
                        fitTrigger = fitTrigger,
                        bleConnected = bleConnected,
                        continuousMode = continuousMode,
                        singleShotBusy = singleShotBusy,
                        liveMm = liveMm,
                        toastMsg = toastMsg,
                        onSelectTab = { activeTab = it },
                        onToggleCanvasFullscreen = { canvasFullscreen = !canvasFullscreen },
                        onOpenCtDialog = { showCtDialog = true },
                        onSelectWall = onSelectWall,
                        onSelectBeam = onSelectBeam,
                        onSetCanvasMode = onSetCanvasMode,
                        onSketchTapWorld = onSketchTapWorld,
                        onCreateDraftPreset = onCreateDraftPreset,
                        onClearDraftWalls = onClearDraftWalls,
                        onToggleBoldrAutoScale = onToggleBoldrAutoScale,
                        onToggleBoldrKeepOrtho = onToggleBoldrKeepOrtho,
                        onToggleBoldrAutoAdvance = onToggleBoldrAutoAdvance,
                        onFlipEdgeAnchor = onFlipEdgeAnchor,
                        onApplyManualWallLength = onApplyManualWallLength,
                        onSelectNextUnmeasured = onSelectNextUnmeasured,
                        onSetLaserTarget = onSetLaserTarget,
                        onSetNextAngle = onSetNextAngle,
                        onSetDrawLineMode = onSetDrawLineMode,
                        onToggleSnapOrtho = onToggleSnapOrtho,
                        onAddWallMm = onAddWallMm,
                        onClosePolygon = onClosePolygon,
                        onUndoWall = onUndoWall,
                        onUpdateProject = onUpdateProject,
                        onAddBeam = onAddBeam,
                        onOpenAngleDialog = onOpenAngleDialog,
                        onMoveBeam = onMoveBeam,
                        onTriggerMeasure = onTriggerMeasure,
                        onToggleContinuous = onToggleContinuous,
                        onTakeLive = onTakeLive
                    )
                } else {
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            if (activeTab == 1) {
                                LaserAndSketchUpTab(
                                    p = palette,
                                    bleConnected = bleConnected,
                                    bleDeviceName = bleDeviceName,
                                    bleStatus = bleStatus,
                                    bleScanning = bleScanning,
                                    scannedDevices = scannedDevices,
                                    showAllBle = showAllBle,
                                    totalBleSeen = totalBleSeen,
                                    lastMm = lastMm,
                                    liveMm = liveMm,
                                    continuousMode = continuousMode,
                                    singleShotBusy = singleShotBusy,
                                    laserOn = laserOn,
                                    voiceEnabled = voiceEnabled,
                                    voiceStyle = voiceStyle,
                                    voiceUnit = voiceUnit,
                                    basisMode = basisMode,
                                    rawStatusHex = rawStatusHex,
                                    pcHost = pcHost,
                                    pushSingleToPc = pushSingleToPc,
                                    pcOnline = pcOnline,
                                    pcStatus = pcStatus,
                                    toastMsg = toastMsg,
                                    onScanBle = onScanBle,
                                    onToggleShowAllBle = onToggleShowAllBle,
                                    onOpenBleAppSettings = onOpenBleAppSettings,
                                    onConnectBle = onConnectBle,
                                    onReconnectBle = onReconnectBle,
                                    onDisconnectBle = onDisconnectBle,
                                    onTriggerMeasure = onTriggerMeasure,
                                    onToggleContinuous = onToggleContinuous,
                                    onTakeLive = onTakeLive,
                                    onLaserOn = onLaserOn,
                                    onLaserOff = onLaserOff,
                                    onToggleVoice = onToggleVoice,
                                    onToggleVoiceUnit = onToggleVoiceUnit,
                                    onSetVoiceStyle = onSetVoiceStyle,
                                    onTestVoice = onTestVoice,
                                    onToggleBasisInvert = onToggleBasisInvert,
                                    onQueryState = onQueryState,
                                    onPcHostChange = onPcHostChange,
                                    onPushSingleToggle = onPushSingleToggle,
                                    onDiscoverPc = onDiscoverPc,
                                    onPingPc = onPingPc,
                                    onPushPlanToSketchUp = onPushPlanToSketchUp
                                )
                            } else {
                                DriveAndProjectsTab(
                                    p = palette,
                                    activeProjectId = project.id,
                                    surveyProjects = surveyProjects,
                                    allDrawings = allProjects,
                                    pcOnline = pcOnline,
                                    pcHost = pcHost,
                                    googleAccount = googleAccount,
                                    driveFiles = driveFiles,
                                    cloudStatus = cloudStatus,
                                    githubRepo = githubRepo,
                                    updateInfo = updateInfo,
                                    updateStatus = updateStatus,
                                    updateProgress = updateProgress,
                                    toastMsg = toastMsg,
                                    onSwitchDrawing = { onSwitchProject(it); activeTab = 0 },
                                    onCreateSurveyProject = { onCreateSurveyProject(it) },
                                    onRenameSurveyProject = onRenameSurveyProject,
                                    onToggleSurveyProjectLock = onToggleSurveyProjectLock,
                                    onDeleteSurveyProject = onDeleteSurveyProject,
                                    onCreateDrawingInProject = { pId, dName -> onCreateDrawingInProject(pId, dName); activeTab = 0 },
                                    onToggleDrawingLock = onToggleDrawingLock,
                                    onDeleteDrawing = onDeleteDrawing,
                                    onSyncWorkspaceWithPc = onSyncWorkspaceWithPc,
                                    onGoogleSignIn = onGoogleSignIn,
                                    onGoogleSignOut = onGoogleSignOut,
                                    onToggleAutoSync = onToggleAutoSync,
                                    onSyncDriveNow = onSyncDriveNow,
                                    onLoadDriveList = onLoadDriveList,
                                    onRestoreDriveFile = { onRestoreDriveFile(it); activeTab = 0 },
                                    onGithubRepoChange = onGithubRepoChange,
                                    onCheckGitHubUpdate = onCheckGitHubUpdate,
                                    onInstallGitHubUpdate = onInstallGitHubUpdate
                                )
                            }
                        }
                        // Landscape Vertical Nav Rail for Tabs B1 / C1 (saves bottom height!)
                        if (isLandscape) {
                            Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(palette.borderStrong))
                            Column(
                                modifier = Modifier
                                    .width(52.dp)
                                    .fillMaxHeight()
                                    .background(palette.surface)
                                    .padding(4.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.Bottom),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                MicroCompactTag("A1", activeTab == 0, palette, Modifier.fillMaxWidth()) { activeTab = 0 }
                                MicroCompactTag("B1", activeTab == 1, palette, Modifier.fillMaxWidth()) { activeTab = 1 }
                                MicroCompactTag("C1", activeTab == 2, palette, Modifier.fillMaxWidth()) { activeTab = 2 }
                            }
                        }
                    }
                }
            }

            // === SLIM BOTTOM NAV (Portrait Only & Hidden in Fullscreen!) ===
            if (!isLandscape && !(activeTab == 0 && canvasFullscreen)) {
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(palette.borderStrong))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.bg)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    MicroCompactTag("A1 · BẢN VẼ", activeTab == 0, palette, modifier = Modifier.weight(1f)) { activeTab = 0 }
                    MicroCompactTag("B1 · THƯỚC/SU", activeTab == 1, palette, modifier = Modifier.weight(1f)) { activeTab = 1 }
                    MicroCompactTag("C1 · DỰ ÁN", activeTab == 2, palette, modifier = Modifier.weight(1f)) { activeTab = 2 }
                }
            }
        }
    }

    // === CT DIALOG ===
    if (showCtDialog) {
        var ctText by remember(project.ceilingHeightMm) { mutableStateOf(project.ceilingHeightMm.toString()) }
        AlertDialog(
            onDismissRequest = { showCtDialog = false },
            containerColor = palette.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("CT — CAO TỪ ĐẤT TỚI TRẦN (MM)", color = palette.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MicroTextInput(value = ctText, onValueChange = { ctText = it.filter { c -> c.isDigit() } }, placeholder = "3000", p = palette, numeric = true)
                    MicroIndexTag("ĐO CT BẰNG THƯỚC NF-274S", true, palette, accentActive = true, modifier = Modifier.fillMaxWidth()) {
                        onSetLaserTarget(LaserTarget.CeilingCT)
                        if (bleConnected) onTriggerMeasure()
                        showCtDialog = false
                    }
                }
            },
            confirmButton = {
                MicroIndexTag("LƯU CT", true, palette) {
                    ctText.toIntOrNull()?.let { if (it >= 500) onUpdateProject(project.copy(ceilingHeightMm = it)) }
                    showCtDialog = false
                }
            },
            dismissButton = {
                MicroIndexTag("ĐÓNG", false, palette) { showCtDialog = false }
            }
        )
    }

    // === RENAME DIALOG ===
    if (showRenameDialog) {
        var nameTxt by remember(project.name) { mutableStateOf(project.name) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = palette.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("TÊN DỰ ÁN / PHÒNG", color = palette.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp) },
            text = { MicroTextInput(value = nameTxt, onValueChange = { nameTxt = it }, placeholder = "Phòng khách", p = palette) },
            confirmButton = {
                MicroIndexTag("LƯU", true, palette) {
                    if (nameTxt.isNotBlank()) onUpdateProject(project.copy(name = nameTxt.trim()))
                    showRenameDialog = false
                }
            },
            dismissButton = { MicroIndexTag("HỦY", false, palette) { showRenameDialog = false } }
        )
    }

    // === EXPORT & SHARE DIALOG ===
    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            containerColor = palette.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("EX-01 · XUẤT BẢN VẼ '${project.name}'", color = palette.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        MicroIndexTag("ĐẨY 3D → SKETCHUP", true, palette, accentActive = true, modifier = Modifier.weight(1f)) {
                            showExportDialog = false
                            onPushPlanToSketchUp("3d")
                        }
                        MicroIndexTag("ĐẨY 2D → SKETCHUP", true, palette, modifier = Modifier.weight(1f)) {
                            showExportDialog = false
                            onPushPlanToSketchUp("2d")
                        }
                    }
                    ExportRow("SKETCHUP 3D (.RB)", "Group: Tường · Sàn · Trần · Dầm", palette,
                        onSave = { showExportDialog = false; onExportAction("rb3d", false) },
                        onShare = { showExportDialog = false; onExportAction("rb3d", true) })
                    ExportRow("SKETCHUP 2D (.RB)", "Mặt bằng 2D liền mạch + Line", palette,
                        onSave = { showExportDialog = false; onExportAction("rb2d", false) },
                        onShare = { showExportDialog = false; onExportAction("rb2d", true) })
                    ExportRow("CAD 2D (.DXF)", "Import SketchUp / AutoCAD", palette,
                        onSave = { showExportDialog = false; onExportAction("dxf", false) },
                        onShare = { showExportDialog = false; onExportAction("dxf", true) })
                    ExportRow("DỰ ÁN (.SIN.JSON)", "Mở trong Plugin SIn", palette,
                        onSave = { showExportDialog = false; onExportAction("json", false) },
                        onShare = { showExportDialog = false; onExportAction("json", true) })
                    ExportRow("BẢNG ĐO (.CSV)", "Excel / Google Sheets", palette,
                        onSave = { showExportDialog = false; onExportAction("csv", false) },
                        onShare = { showExportDialog = false; onExportAction("csv", true) })
                }
            },
            confirmButton = { MicroIndexTag("ĐÓNG", false, palette) { showExportDialog = false } }
        )
    }

    // === DIAGONAL TRIANGULATION ANGLE CALCULATOR (Δ) ===
    if (showAngleDialog) {
        val aVal = triA.toDoubleOrNull() ?: 0.0
        val bVal = triB.toDoubleOrNull() ?: 0.0
        val cVal = triDiag.toDoubleOrNull() ?: 0.0
        val valid = aVal > 50 && bVal > 50 && cVal > 50 && (aVal + bVal > cVal) && (aVal + cVal > bVal) && (bVal + cVal > aVal)
        val interiorDeg = if (valid) {
            val cosTheta = ((aVal * aVal + bVal * bVal - cVal * cVal) / (2.0 * aVal * bVal)).coerceIn(-1.0, 1.0)
            Math.toDegrees(acos(cosTheta))
        } else null
        var turnLeft by remember { mutableStateOf(true) }
        val baseWallAngle = (project.walls.find { it.id == selectedWallId } ?: project.walls.lastOrNull())?.angleRad?.let {
            Math.toDegrees(it).toFloat()
        } ?: nextAngleDeg

        AlertDialog(
            onDismissRequest = onDismissAngleDialog,
            containerColor = palette.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = {
                Text("Δ-01 · ĐO GÓC TƯỜNG CHÉO (TAM GIÁC)", color = palette.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(
                        "Đo cạnh tường 1 (A), cạnh tường chéo 2 (B) và đường chéo (C) nối 2 đầu xa — tính góc bằng Định luật Cosin, chính xác ±0.1° (không bị nhiễu sắt thép như la bàn).",
                        color = palette.inkMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        MicroTextInput(triA, { onTriValuesChange(it.filter { c -> c.isDigit() }, triB, triDiag) }, "A · Tường 1 (mm)", palette, Modifier.weight(1f), numeric = true)
                        MicroIndexTag("ĐO", bleConnected, palette, accentActive = bleConnected) {
                            onSetLaserTarget(LaserTarget.TriangulateA)
                            if (bleConnected) onTriggerMeasure()
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        MicroTextInput(triB, { onTriValuesChange(triA, it.filter { c -> c.isDigit() }, triDiag) }, "B · Tường chéo (mm)", palette, Modifier.weight(1f), numeric = true)
                        MicroIndexTag("ĐO", bleConnected, palette, accentActive = bleConnected) {
                            onSetLaserTarget(LaserTarget.TriangulateB)
                            if (bleConnected) onTriggerMeasure()
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        MicroTextInput(triDiag, { onTriValuesChange(triA, triB, it.filter { c -> c.isDigit() }) }, "C · Đường chéo (mm)", palette, Modifier.weight(1f), numeric = true)
                        MicroIndexTag("ĐO", bleConnected, palette, accentActive = bleConnected) {
                            onSetLaserTarget(LaserTarget.TriangulateDiag)
                            if (bleConnected) onTriggerMeasure()
                        }
                    }
                    Box(modifier = Modifier.fillMaxWidth().background(palette.surface).border(1.dp, palette.borderStrong).padding(8.dp)) {
                        if (interiorDeg != null) {
                            val turnDeg = 180.0 - interiorDeg
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("GÓC TRONG: ${String.format(Locale.US, "%.2f", interiorDeg)}°", color = palette.laserAccent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                Text("GÓC BẺ HƯỚNG: ${String.format(Locale.US, "%.2f", turnDeg)}°", color = palette.ink, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp)
                            }
                        } else {
                            Text("Nhập đủ A, B, C hợp lệ để tính góc", color = palette.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                        MicroIndexTag("↺ RẼ TRÁI", turnLeft, palette, Modifier.weight(1f)) { turnLeft = true }
                        MicroIndexTag("↻ RẼ PHẢI", !turnLeft, palette, Modifier.weight(1f)) { turnLeft = false }
                    }
                }
            },
            confirmButton = {
                if (interiorDeg != null) {
                    MicroIndexTag("ÁP DỤNG & VẼ B →", true, palette, accentActive = true) {
                        val turn = (180.0 - interiorDeg).toFloat()
                        val targetAngle = if (turnLeft) baseWallAngle + turn else baseWallAngle - turn
                        val norm = ((targetAngle % 360f) + 360f) % 360f
                        onApplyTriAngle(norm, bVal.roundToInt())
                    }
                }
            },
            dismissButton = {
                MicroIndexTag("ĐÓNG", false, palette, onClick = onDismissAngleDialog)
            }
        )
    }
    }
}

@Composable
private fun ExportRow(title: String, sub: String, p: SInPalette, onSave: () -> Unit, onShare: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(p.surface)
            .border(1.dp, p.border)
            .padding(8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = p.ink, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp)
            Text(sub, color = p.inkMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag("LƯU", false, p, onClick = onSave)
            MicroIndexTag("GỬI", true, p, onClick = onShare)
        }
    }
}

// =========================================================================
// TAB A1: MAXIMIZED FLOORPLAN CANVAS (PORTRAIT + LANDSCAPE + FULLSCREEN)
// =========================================================================
@Composable
private fun FloorPlanTab(
    p: SInPalette,
    project: FloorPlanProject,
    isLandscape: Boolean,
    canvasFullscreen: Boolean,
    activeTab: Int,
    selectedWallId: String?,
    selectedBeamId: String?,
    laserTarget: LaserTarget,
    nextAngleDeg: Float,
    drawLineMode: Boolean,
    snapOrtho: Boolean,
    canvasMode: CanvasInteractionMode,
    sketchAnchorPin: Offset?,
    boldrAutoScale: Boolean,
    boldrKeepOrtho: Boolean,
    boldrAutoAdvance: Boolean,
    flipEdgeAnchor: Boolean,
    fitTrigger: Int,
    bleConnected: Boolean,
    continuousMode: Boolean,
    singleShotBusy: Boolean,
    liveMm: Int?,
    toastMsg: String,
    onSelectTab: (Int) -> Unit,
    onToggleCanvasFullscreen: () -> Unit,
    onOpenCtDialog: () -> Unit,
    onSelectWall: (String?) -> Unit,
    onSelectBeam: (String?) -> Unit,
    onSetCanvasMode: (CanvasInteractionMode) -> Unit,
    onSketchTapWorld: (Float, Float, Boolean) -> Unit,
    onCreateDraftPreset: (String) -> Unit,
    onClearDraftWalls: () -> Unit,
    onToggleBoldrAutoScale: () -> Unit,
    onToggleBoldrKeepOrtho: () -> Unit,
    onToggleBoldrAutoAdvance: () -> Unit,
    onFlipEdgeAnchor: () -> Unit,
    onApplyManualWallLength: (String, Int) -> Unit,
    onSelectNextUnmeasured: () -> Unit,
    onSetLaserTarget: (LaserTarget) -> Unit,
    onSetNextAngle: (Float) -> Unit,
    onSetDrawLineMode: (Boolean) -> Unit,
    onToggleSnapOrtho: () -> Unit,
    onAddWallMm: (Int) -> Unit,
    onClosePolygon: () -> Unit,
    onUndoWall: () -> Unit,
    onUpdateProject: (FloorPlanProject) -> Unit,
    onAddBeam: () -> Unit,
    onOpenAngleDialog: () -> Unit,
    onMoveBeam: (String, Float, Float) -> Unit,
    onTriggerMeasure: () -> Unit,
    onToggleContinuous: () -> Unit,
    onTakeLive: () -> Unit
) {
    val selectedWall = project.walls.find { it.id == selectedWallId }
    val selectedBeam = project.beams.find { it.id == selectedBeamId }
    val drawStartPoint = project.walls.lastOrNull()?.let { Offset(it.x2, it.y2) } ?: Offset.Zero
    val doneCount = project.measuredWallCount()
    val areaStr = String.format(Locale.US, "%.2f", project.computeAreaSqm())

    var controlsExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(selectedWallId, selectedBeamId) {
        if (selectedWallId != null || selectedBeamId != null) {
            controlsExpanded = true
        }
    }
    val showFullDrawer = controlsExpanded || selectedWall != null || selectedBeam != null

    @Composable
    fun ContextualPanelBody() {
        when {
            selectedWall != null -> WallInspector(
                p = p,
                project = project,
                wall = selectedWall,
                bleConnected = bleConnected,
                singleShotBusy = singleShotBusy,
                continuousMode = continuousMode,
                liveMm = liveMm,
                boldrKeepOrtho = boldrKeepOrtho,
                boldrAutoAdvance = boldrAutoAdvance,
                flipEdgeAnchor = flipEdgeAnchor,
                onUpdateProject = onUpdateProject,
                onApplyManualWallLength = onApplyManualWallLength,
                onFlipEdgeAnchor = onFlipEdgeAnchor,
                onToggleBoldrKeepOrtho = onToggleBoldrKeepOrtho,
                onToggleBoldrAutoAdvance = onToggleBoldrAutoAdvance,
                onTriggerMeasure = onTriggerMeasure,
                onToggleContinuous = onToggleContinuous,
                onTakeLive = onTakeLive,
                onSetLaserTarget = { tgt ->
                    onSetLaserTarget(tgt)
                    if (bleConnected) onTriggerMeasure()
                },
                onDeleteWall = {
                    onUpdateProject(project.copy(walls = project.walls.filterNot { it.id == selectedWall.id }))
                    onSelectWall(null)
                    controlsExpanded = false
                },
                onClose = {
                    onSelectWall(null)
                    controlsExpanded = false
                }
            )

            selectedBeam != null -> BeamInspector(
                p = p,
                project = project,
                beam = selectedBeam,
                onUpdateProject = onUpdateProject,
                onSetLaserTarget = { tgt ->
                    onSetLaserTarget(tgt)
                    if (bleConnected) onTriggerMeasure()
                },
                onDeleteBeam = {
                    onUpdateProject(project.copy(beams = project.beams.filterNot { it.id == selectedBeam.id }))
                    onSelectBeam(null)
                    controlsExpanded = false
                },
                onClose = {
                    onSelectBeam(null)
                    controlsExpanded = false
                }
            )

            canvasMode == CanvasInteractionMode.SKETCH -> Box(Modifier.verticalScroll(rememberScrollState())) {
                BoldrSketchControls(
                    p = p,
                    drawLineMode = drawLineMode,
                    snapOrtho = snapOrtho,
                    wallCount = project.walls.size,
                    toastMsg = toastMsg,
                    onSetDrawLineMode = onSetDrawLineMode,
                    onToggleSnapOrtho = onToggleSnapOrtho,
                    onCreateDraftPreset = onCreateDraftPreset,
                    onClosePolygon = onClosePolygon,
                    onUndoWall = onUndoWall,
                    onClearDraftWalls = onClearDraftWalls,
                    onSwitchToAssign = { onSetCanvasMode(CanvasInteractionMode.ASSIGN) },
                    onAddBeam = onAddBeam,
                    onOpenAngleDialog = onOpenAngleDialog
                )
            }

            canvasMode == CanvasInteractionMode.ASSIGN -> Box(Modifier.verticalScroll(rememberScrollState())) {
                BoldrAssignControls(
                    p = p,
                    project = project,
                    bleConnected = bleConnected,
                    singleShotBusy = singleShotBusy,
                    continuousMode = continuousMode,
                    liveMm = liveMm,
                    boldrAutoScale = boldrAutoScale,
                    boldrKeepOrtho = boldrKeepOrtho,
                    boldrAutoAdvance = boldrAutoAdvance,
                    toastMsg = toastMsg,
                    onToggleBoldrAutoScale = onToggleBoldrAutoScale,
                    onToggleBoldrKeepOrtho = onToggleBoldrKeepOrtho,
                    onToggleBoldrAutoAdvance = onToggleBoldrAutoAdvance,
                    onSelectNextUnmeasured = onSelectNextUnmeasured,
                    onTriggerMeasure = onTriggerMeasure,
                    onToggleContinuous = onToggleContinuous,
                    onTakeLive = onTakeLive,
                    onAddBeam = onAddBeam,
                    onOpenAngleDialog = onOpenAngleDialog
                )
            }

            else -> Box(Modifier.verticalScroll(rememberScrollState())) {
                WallDrawControls(
                    p = p,
                    nextAngleDeg = nextAngleDeg,
                    drawLineMode = drawLineMode,
                    snapOrtho = snapOrtho,
                    bleConnected = bleConnected,
                    continuousMode = continuousMode,
                    singleShotBusy = singleShotBusy,
                    liveMm = liveMm,
                    toastMsg = toastMsg,
                    onSetDrawLineMode = onSetDrawLineMode,
                    onToggleSnapOrtho = onToggleSnapOrtho,
                    onSetNextAngle = onSetNextAngle,
                    onAddWallMm = onAddWallMm,
                    onClosePolygon = onClosePolygon,
                    onUndoWall = onUndoWall,
                    onAddBeam = onAddBeam,
                    onOpenAngleDialog = onOpenAngleDialog,
                    onTriggerMeasure = {
                        onSetLaserTarget(LaserTarget.NewWall)
                        onTriggerMeasure()
                    },
                    onToggleContinuous = onToggleContinuous,
                    onTakeLive = {
                        onSetLaserTarget(LaserTarget.NewWall)
                        onTakeLive()
                    }
                )
            }
        }
    }

    // === 1. EDGE-TO-EDGE FULLSCREEN CANVAS MODE (>95% Screen Area!) ===
    if (canvasFullscreen) {
        Box(modifier = Modifier.fillMaxSize()) {
            FloorPlanCanvas(
                project = project,
                palette = p,
                interactionMode = canvasMode,
                sketchAnchorPoint = sketchAnchorPin,
                selectedWallId = selectedWallId,
                selectedBeamId = selectedBeamId,
                flipEdgeAnchor = flipEdgeAnchor,
                nextWallAngleDeg = nextAngleDeg,
                snapOrtho = snapOrtho,
                drawStartPoint = drawStartPoint,
                drawLineMode = drawLineMode,
                fitTrigger = fitTrigger,
                modifier = Modifier.fillMaxSize(),
                onSelectWall = onSelectWall,
                onSelectBeam = onSelectBeam,
                onSketchTapWorld = onSketchTapWorld,
                onAimDirectionDeg = onSetNextAngle,
                onMoveBeam = onMoveBeam
            )

            // Floating compact target / live indicator top-center
            if (continuousMode || laserTarget !is LaserTarget.NewWall) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 6.dp)
                        .background(if (continuousMode) p.activeFill else p.laserAccent)
                        .border(1.dp, p.borderStrong)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (continuousMode) (if (liveMm != null) "LIVE ${liveMm}MM" else "LIVE...")
                        else laserTarget.hint.uppercase(),
                        color = if (continuousMode) p.activeInk else Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp
                    )
                    if (laserTarget !is LaserTarget.NewWall) {
                        MicroCompactTag("✕", false, p) {
                            onSetLaserTarget(LaserTarget.NewWall)
                            onSelectWall(null)
                        }
                    }
                }
            }

            // Floating 1-thumb capture + exit fullscreen bottom-right
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MicroCompactTag("CT:${project.ceilingHeightMm}", false, p, onClick = onOpenCtDialog)
                if (continuousMode) {
                    MicroCompactTag(if (liveMm != null) "LẤY $liveMm" else "LẤY", true, p, accentActive = true, onClick = onTakeLive)
                    MicroCompactTag("■", false, p, onClick = onToggleContinuous)
                } else {
                    MicroCompactTag(
                        if (singleShotBusy) "..." else "ĐO 1 PHÁT",
                        true,
                        p,
                        accentActive = bleConnected,
                        onClick = onTriggerMeasure
                    )
                }
                MicroCompactTag("⤡ THOÁT", true, p, onClick = onToggleCanvasFullscreen)
            }
        }
        return
    }

    // === 2. LANDSCAPE SPLIT LAYOUT (Full-Height Canvas Left + Slim Collapsible Rail/Drawer Right) ===
    if (isLandscape) {
        Row(modifier = Modifier.fillMaxSize()) {
            // Maximized Left Canvas (85%–92% width × 100% viewport height)
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                FloorPlanCanvas(
                    project = project,
                    palette = p,
                    interactionMode = canvasMode,
                    sketchAnchorPoint = sketchAnchorPin,
                    selectedWallId = selectedWallId,
                    selectedBeamId = selectedBeamId,
                    flipEdgeAnchor = flipEdgeAnchor,
                    nextWallAngleDeg = nextAngleDeg,
                    snapOrtho = snapOrtho,
                    drawStartPoint = drawStartPoint,
                    drawLineMode = drawLineMode,
                    fitTrigger = fitTrigger,
                    modifier = Modifier.fillMaxSize(),
                    onSelectWall = onSelectWall,
                    onSelectBeam = onSelectBeam,
                    onSketchTapWorld = onSketchTapWorld,
                    onAimDirectionDeg = onSetNextAngle,
                    onMoveBeam = onMoveBeam
                )

                // Compact top-center spec / live bar inside landscape canvas
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MicroCompactTag("CT:${project.ceilingHeightMm}✎", true, p, onClick = onOpenCtDialog)
                    Box(
                        modifier = Modifier
                            .background(p.canvasBg.copy(alpha = 0.9f))
                            .border(1.dp, p.border)
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Text(
                            "${areaStr}M² · ✓$doneCount/${project.walls.size}",
                            color = p.ink,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (continuousMode) {
                        MicroCompactTag(if (liveMm != null) "LIVE $liveMm · LẤY" else "LIVE...", true, p, accentActive = true, onClick = onTakeLive)
                    }
                }
            }

            Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(p.borderStrong))

            // Right Collapsible Tool Rail (54dp) OR Side Inspector Drawer (254dp)
            if (!showFullDrawer) {
                Column(
                    modifier = Modifier
                        .width(54.dp)
                        .fillMaxHeight()
                        .background(p.surface)
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    MicroCompactTag("«", true, p, Modifier.fillMaxWidth()) { controlsExpanded = true }
                    MicroCompactTag("✎", canvasMode == CanvasInteractionMode.SKETCH, p, Modifier.fillMaxWidth()) {
                        onSetCanvasMode(CanvasInteractionMode.SKETCH)
                    }
                    MicroCompactTag("⌖", canvasMode == CanvasInteractionMode.ASSIGN, p, accentActive = canvasMode == CanvasInteractionMode.ASSIGN, modifier = Modifier.fillMaxWidth()) {
                        onSetCanvasMode(CanvasInteractionMode.ASSIGN)
                    }
                    MicroCompactTag("➤", canvasMode == CanvasInteractionMode.AIM, p, Modifier.fillMaxWidth()) {
                        onSetCanvasMode(CanvasInteractionMode.AIM)
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.border))
                    if (canvasMode == CanvasInteractionMode.SKETCH) {
                        MicroCompactTag("HCN", false, p, Modifier.fillMaxWidth()) { onCreateDraftPreset("RECT") }
                        MicroCompactTag("KHÉP", project.walls.size >= 2, p, Modifier.fillMaxWidth(), onClick = onClosePolygon)
                    } else if (continuousMode) {
                        MicroCompactTag("LẤY", liveMm != null, p, accentActive = liveMm != null, modifier = Modifier.fillMaxWidth(), onClick = onTakeLive)
                        MicroCompactTag("■", true, p, Modifier.fillMaxWidth(), onClick = onToggleContinuous)
                    } else {
                        MicroCompactTag(if (singleShotBusy) "..." else "ĐO", true, p, accentActive = bleConnected, modifier = Modifier.fillMaxWidth(), onClick = onTriggerMeasure)
                        MicroCompactTag("LIÊN", false, p, Modifier.fillMaxWidth(), onClick = onToggleContinuous)
                    }
                    Spacer(Modifier.weight(1f))
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                    MicroCompactTag("A1", activeTab == 0, p, Modifier.fillMaxWidth()) { onSelectTab(0) }
                    MicroCompactTag("B1", activeTab == 1, p, Modifier.fillMaxWidth()) { onSelectTab(1) }
                    MicroCompactTag("C1", activeTab == 2, p, Modifier.fillMaxWidth()) { onSelectTab(2) }
                }
            } else {
                Column(
                    modifier = Modifier
                        .width(256.dp)
                        .fillMaxHeight()
                        .background(p.surface)
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MicroCompactTag("✎", canvasMode == CanvasInteractionMode.SKETCH, p, Modifier.weight(1f)) { onSetCanvasMode(CanvasInteractionMode.SKETCH) }
                        MicroCompactTag("⌖", canvasMode == CanvasInteractionMode.ASSIGN, p, accentActive = canvasMode == CanvasInteractionMode.ASSIGN, modifier = Modifier.weight(1f)) { onSetCanvasMode(CanvasInteractionMode.ASSIGN) }
                        MicroCompactTag("➤", canvasMode == CanvasInteractionMode.AIM, p, Modifier.weight(1f)) { onSetCanvasMode(CanvasInteractionMode.AIM) }
                        MicroCompactTag("»", true, p) {
                            controlsExpanded = false
                            onSelectWall(null)
                            onSelectBeam(null)
                        }
                    }
                    if (laserTarget !is LaserTarget.NewWall) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(p.laserAccent)
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                laserTarget.hint.uppercase(),
                                color = Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            MicroCompactTag("✕", false, p) {
                                onSetLaserTarget(LaserTarget.NewWall)
                                onSelectWall(null)
                            }
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        ContextualPanelBody()
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        MicroCompactTag("A1", activeTab == 0, p, Modifier.weight(1f)) { onSelectTab(0) }
                        MicroCompactTag("B1", activeTab == 1, p, Modifier.weight(1f)) { onSelectTab(1) }
                        MicroCompactTag("C1", activeTab == 2, p, Modifier.weight(1f)) { onSelectTab(2) }
                    }
                }
            }
        }
        return
    }

    // === 3. PORTRAIT MAXIMIZED LAYOUT (Single Slim Top Bar + Maximized Canvas + Collapsible Bottom Tray) ===
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 4.dp)) {
        // Combined Single Ultra-Slim Mode + CT/Area Strip (~28dp total!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MicroCompactTag("✎ PHÁC", canvasMode == CanvasInteractionMode.SKETCH, p) { onSetCanvasMode(CanvasInteractionMode.SKETCH) }
            MicroCompactTag("⌖ ĐO CẠNH", canvasMode == CanvasInteractionMode.ASSIGN, p, accentActive = canvasMode == CanvasInteractionMode.ASSIGN) { onSetCanvasMode(CanvasInteractionMode.ASSIGN) }
            MicroCompactTag("➤ NỐI TIẾP", canvasMode == CanvasInteractionMode.AIM, p) { onSetCanvasMode(CanvasInteractionMode.AIM) }
            MicroCompactTag("CT:${project.ceilingHeightMm}✎", true, p, onClick = onOpenCtDialog)
            Box(
                modifier = Modifier
                    .background(p.surface)
                    .border(1.dp, p.border)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            ) {
                Text(
                    "${areaStr}M² · ✓$doneCount/${project.walls.size}",
                    color = p.ink,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Continuous LIVE strip when active
        if (continuousMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp)
                    .background(p.activeFill)
                    .border(1.dp, p.laserAccent)
                    .padding(horizontal = 7.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (liveMm != null) "[LIVE] $liveMm MM (${String.format(Locale.US, "%.3f", liveMm / 1000.0)}M)"
                    else "[LIVE] ĐANG ĐO LIÊN TIẾP...",
                    color = p.activeInk,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    MicroCompactTag("LẤY SỐ ĐO", true, p, accentActive = true, onClick = onTakeLive)
                    MicroCompactTag("■ DỪNG", false, p, onClick = onToggleContinuous)
                }
            }
        }

        // Laser Target Banner when measuring specific field
        if (laserTarget !is LaserTarget.NewWall) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp)
                    .background(p.laserAccent)
                    .padding(horizontal = 7.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "TARGET → ${laserTarget.hint.uppercase()}",
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (bleConnected && continuousMode && liveMm != null) {
                        MicroCompactTag("LẤY $liveMm", true, p, onClick = onTakeLive)
                    } else if (bleConnected) {
                        MicroCompactTag(if (singleShotBusy) "..." else "ĐO 1 PHÁT", true, p, onClick = onTriggerMeasure)
                    }
                    MicroCompactTag("✕", false, p) {
                        onSetLaserTarget(LaserTarget.NewWall)
                        onSelectWall(null)
                    }
                }
            }
        }

        // MAXIMIZED Interactive BOLDR 2D Blueprint Canvas (~78–82% screen height when tray collapsed!)
        FloorPlanCanvas(
            project = project,
            palette = p,
            interactionMode = canvasMode,
            sketchAnchorPoint = sketchAnchorPin,
            selectedWallId = selectedWallId,
            selectedBeamId = selectedBeamId,
            flipEdgeAnchor = flipEdgeAnchor,
            nextWallAngleDeg = nextAngleDeg,
            snapOrtho = snapOrtho,
            drawStartPoint = drawStartPoint,
            drawLineMode = drawLineMode,
            fitTrigger = fitTrigger,
            modifier = Modifier.fillMaxWidth().weight(1f),
            onSelectWall = onSelectWall,
            onSelectBeam = onSelectBeam,
            onSketchTapWorld = onSketchTapWorld,
            onAimDirectionDeg = onSetNextAngle,
            onMoveBeam = onMoveBeam
        )

        Spacer(Modifier.height(4.dp))

        // COLLAPSIBLE BOTTOM CONTROL TRAY
        if (!showFullDrawer) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(p.surface)
                    .border(1.dp, p.borderStrong)
                    .padding(horizontal = 5.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (canvasMode) {
                    CanvasInteractionMode.SKETCH -> {
                        MicroCompactTag("▭ HCN", true, p, Modifier.weight(0.95f)) { onCreateDraftPreset("RECT") }
                        MicroCompactTag("⌐ L", false, p, Modifier.weight(0.65f)) { onCreateDraftPreset("L") }
                        MicroCompactTag("KHÉP", project.walls.size >= 2, p, Modifier.weight(0.75f), onClick = onClosePolygon)
                        MicroCompactTag("→ ĐO", project.walls.isNotEmpty(), p, accentActive = project.walls.isNotEmpty(), modifier = Modifier.weight(0.8f)) {
                            onSetCanvasMode(CanvasInteractionMode.ASSIGN)
                        }
                    }
                    CanvasInteractionMode.ASSIGN -> {
                        MicroCompactTag("CẠNH $doneCount/${project.walls.size}", false, p, Modifier.weight(0.95f), onClick = onSelectNextUnmeasured)
                        if (continuousMode) {
                            MicroCompactTag("■ DỪNG", true, p, Modifier.weight(0.75f), onClick = onToggleContinuous)
                            MicroCompactTag(if (liveMm != null) "LẤY $liveMm" else "LẤY", liveMm != null, p, accentActive = liveMm != null, modifier = Modifier.weight(1f), onClick = onTakeLive)
                        } else {
                            MicroCompactTag("LIÊN TIẾP", false, p, Modifier.weight(0.85f), onClick = onToggleContinuous)
                            MicroCompactTag(if (singleShotBusy) "..." else "ĐO 1 PHÁT", true, p, accentActive = bleConnected, modifier = Modifier.weight(1.05f), onClick = onTriggerMeasure)
                        }
                    }
                    CanvasInteractionMode.AIM -> {
                        MicroCompactTag("+ DẦM", false, p, Modifier.weight(0.75f), onClick = onAddBeam)
                        if (continuousMode) {
                            MicroCompactTag("■ DỪNG", true, p, Modifier.weight(0.75f), onClick = onToggleContinuous)
                            MicroCompactTag(if (liveMm != null) "LẤY $liveMm" else "LẤY", liveMm != null, p, accentActive = liveMm != null, modifier = Modifier.weight(1f), onClick = onTakeLive)
                        } else {
                            MicroCompactTag("LIÊN TIẾP", false, p, Modifier.weight(0.85f), onClick = onToggleContinuous)
                            MicroCompactTag(if (singleShotBusy) "..." else "ĐO 1 PHÁT", true, p, accentActive = bleConnected, modifier = Modifier.weight(1.05f), onClick = onTriggerMeasure)
                        }
                    }
                }
                MicroCompactTag("▲", true, p) { controlsExpanded = true }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(p.surface)
                    .border(1.dp, p.borderStrong)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(p.inputBg)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        toastMsg,
                        color = p.inkMuted,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(6.dp))
                    MicroCompactTag("▼ THU GỌN", true, p) {
                        controlsExpanded = false
                        onSelectWall(null)
                        onSelectBeam(null)
                    }
                }
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.border))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 144.dp, max = 232.dp)
                        .padding(8.dp)
                ) {
                    ContextualPanelBody()
                }
            }
        }
    }
}

@Composable
private fun BoldrSketchControls(
    p: SInPalette,
    drawLineMode: Boolean,
    snapOrtho: Boolean,
    wallCount: Int,
    toastMsg: String,
    onSetDrawLineMode: (Boolean) -> Unit,
    onToggleSnapOrtho: () -> Unit,
    onCreateDraftPreset: (String) -> Unit,
    onClosePolygon: () -> Unit,
    onUndoWall: () -> Unit,
    onClearDraftWalls: () -> Unit,
    onSwitchToAssign: () -> Unit,
    onAddBeam: () -> Unit,
    onOpenAngleDialog: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        // Row 1: Instant BOLDR Room Presets + Wall/Line + H/V Snap
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag("▭ PHÒNG HCN", true, p, modifier = Modifier.weight(1.1f)) { onCreateDraftPreset("RECT") }
            MicroIndexTag("⌐ CHỮ L", true, p, modifier = Modifier.weight(0.85f)) { onCreateDraftPreset("L") }
            MicroIndexTag(if (drawLineMode) "LINE" else "TƯỜNG", false, p, modifier = Modifier.weight(0.75f)) { onSetDrawLineMode(!drawLineMode) }
            MicroIndexTag(if (snapOrtho) "[x] H/V" else "[ ] TỰ DO", false, p, modifier = Modifier.weight(0.8f), onClick = onToggleSnapOrtho)
        }

        Text(
            toastMsg,
            color = p.ink,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Row 2: Sketch completion actions
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag("KHÉP KÍN", wallCount >= 2, p, modifier = Modifier.weight(1f), onClick = onClosePolygon)
            MicroIndexTag("→ SANG ĐO CẠNH", wallCount >= 1, p, accentActive = wallCount >= 1, modifier = Modifier.weight(1.3f), onClick = onSwitchToAssign)
            MicroIndexTag("UNDO", false, p, modifier = Modifier.weight(0.7f), onClick = onUndoWall)
        }

        // Row 3: Extras
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag("GÓC Δ", false, p, modifier = Modifier.weight(1f), onClick = onOpenAngleDialog)
            MicroIndexTag("+ DẦM", false, p, modifier = Modifier.weight(1f), onClick = onAddBeam)
            MicroIndexTag("XÓA PHÁC THẢO", false, p, modifier = Modifier.weight(1.2f), onClick = onClearDraftWalls)
        }
    }
}

@Composable
private fun BoldrAssignControls(
    p: SInPalette,
    project: FloorPlanProject,
    bleConnected: Boolean,
    singleShotBusy: Boolean,
    continuousMode: Boolean,
    liveMm: Int?,
    boldrAutoScale: Boolean,
    boldrKeepOrtho: Boolean,
    boldrAutoAdvance: Boolean,
    toastMsg: String,
    onToggleBoldrAutoScale: () -> Unit,
    onToggleBoldrKeepOrtho: () -> Unit,
    onToggleBoldrAutoAdvance: () -> Unit,
    onSelectNextUnmeasured: () -> Unit,
    onTriggerMeasure: () -> Unit,
    onToggleContinuous: () -> Unit,
    onTakeLive: () -> Unit,
    onAddBeam: () -> Unit,
    onOpenAngleDialog: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        // Row 1: BOLDR CAD Constraints
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag(if (boldrAutoScale) "[x] SCALE ĐẦU" else "[ ] SCALE ĐẦU", boldrAutoScale, p, modifier = Modifier.weight(1f), onClick = onToggleBoldrAutoScale)
            MicroIndexTag(if (boldrKeepOrtho) "[x] GIỮ 90°" else "[ ] TỰ DO", boldrKeepOrtho, p, modifier = Modifier.weight(0.95f), onClick = onToggleBoldrKeepOrtho)
            MicroIndexTag(if (boldrAutoAdvance) "[x] TỰ CHUYỂN" else "[ ] TỰ CHUYỂN", boldrAutoAdvance, p, modifier = Modifier.weight(1.05f), onClick = onToggleBoldrAutoAdvance)
        }

        Text(
            toastMsg,
            color = p.ink,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Row 2: Select next unmeasured edge + Measure buttons
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag(
                text = "CHỌN CẠNH (${project.measuredWallCount()}/${project.walls.size})",
                active = true,
                p = p,
                modifier = Modifier.weight(1.25f),
                onClick = onSelectNextUnmeasured
            )
            if (continuousMode) {
                MicroIndexTag("■ DỪNG", true, p, onClick = onToggleContinuous)
                MicroIndexTag(if (liveMm != null) "LẤY $liveMm" else "LẤY", liveMm != null, p, accentActive = liveMm != null, onClick = onTakeLive)
            } else {
                MicroIndexTag("LIÊN TIẾP", false, p, onClick = onToggleContinuous)
                MicroIndexTag(if (singleShotBusy) "ĐANG ĐO..." else "ĐO 1 PHÁT", true, p, accentActive = bleConnected, onClick = onTriggerMeasure)
            }
        }

        // Row 3: Structural additions
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag("GÓC Δ", false, p, modifier = Modifier.weight(1f), onClick = onOpenAngleDialog)
            MicroIndexTag("+ DẦM", false, p, modifier = Modifier.weight(1f), onClick = onAddBeam)
        }
    }
}

@Composable
private fun WallDrawControls(
    p: SInPalette,
    nextAngleDeg: Float,
    drawLineMode: Boolean,
    snapOrtho: Boolean,
    bleConnected: Boolean,
    continuousMode: Boolean,
    singleShotBusy: Boolean,
    liveMm: Int?,
    toastMsg: String,
    onSetDrawLineMode: (Boolean) -> Unit,
    onToggleSnapOrtho: () -> Unit,
    onSetNextAngle: (Float) -> Unit,
    onAddWallMm: (Int) -> Unit,
    onClosePolygon: () -> Unit,
    onUndoWall: () -> Unit,
    onAddBeam: () -> Unit,
    onOpenAngleDialog: () -> Unit,
    onTriggerMeasure: () -> Unit,
    onToggleContinuous: () -> Unit,
    onTakeLive: () -> Unit
) {
    var manualLen by remember { mutableStateOf("") }
    var customAngle by remember(nextAngleDeg) { mutableStateOf(nextAngleDeg.roundToInt().toString()) }

    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        // Row 1: Wall vs Line-Only Mode + Snap 45° + Live Aimed Angle (tap canvas to aim!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MicroIndexTag("TƯỜNG", !drawLineMode, p, modifier = Modifier.weight(0.9f)) { onSetDrawLineMode(false) }
            MicroIndexTag("NÉT LINE", drawLineMode, p, modifier = Modifier.weight(0.95f)) { onSetDrawLineMode(true) }
            MicroIndexTag(
                text = if (snapOrtho) "[x] 45°" else "[ ] TỰ DO",
                active = false,
                p = p,
                modifier = Modifier.weight(0.85f),
                onClick = onToggleSnapOrtho
            )
            MicroTextInput(
                value = customAngle,
                onValueChange = { s ->
                    customAngle = s
                    s.toFloatOrNull()?.let { onSetNextAngle(it) }
                },
                placeholder = "0°",
                p = p,
                numeric = true,
                modifier = Modifier.width(54.dp)
            )
        }

        // Hint line reminding tap-to-aim on canvas + live status
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "CHẠM LÊN KHUNG BẢN VẼ ĐỂ XOAY HƯỚNG ĐO",
                color = p.inkMuted,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                toastMsg,
                color = p.ink,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Row 2: Manual mm + Add + Continuous (Live-only + Take) / Single Measure (1-shot auto-off)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MicroTextInput(
                value = manualLen,
                onValueChange = { manualLen = it.filter { c -> c.isDigit() } },
                placeholder = if (drawLineMode) "DÀI LINE (MM)..." else "DÀI TƯỜNG (MM)...",
                p = p,
                numeric = true,
                modifier = Modifier.weight(1f)
            )
            MicroIndexTag("+ VẼ", false, p) {
                manualLen.toIntOrNull()?.let { onAddWallMm(it); manualLen = "" }
            }
            if (continuousMode) {
                MicroIndexTag(
                    text = "■ DỪNG",
                    active = true,
                    p = p,
                    onClick = onToggleContinuous
                )
                MicroIndexTag(
                    text = if (liveMm != null) "LẤY $liveMm" else "LẤY SỐ ĐO",
                    active = liveMm != null,
                    p = p,
                    accentActive = liveMm != null,
                    onClick = onTakeLive
                )
            } else {
                MicroIndexTag(
                    text = "LIÊN TIẾP",
                    active = false,
                    p = p,
                    onClick = onToggleContinuous
                )
                MicroIndexTag(
                    text = if (singleShotBusy) "ĐANG ĐO..." else if (bleConnected) "ĐO 1 PHÁT" else "ĐO*",
                    active = true,
                    p = p,
                    accentActive = bleConnected,
                    onClick = onTriggerMeasure
                )
            }
        }

        // Row 3: Floorplan structural actions
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MicroIndexTag("GÓC Δ", true, p, modifier = Modifier.weight(0.95f), onClick = onOpenAngleDialog)
            MicroIndexTag("+ DẦM", false, p, modifier = Modifier.weight(0.85f), onClick = onAddBeam)
            MicroIndexTag("KHÉP KÍN", false, p, modifier = Modifier.weight(0.95f), onClick = onClosePolygon)
            MicroIndexTag("UNDO", false, p, modifier = Modifier.weight(0.65f), onClick = onUndoWall)
        }
    }
}

@Composable
private fun WallInspector(
    p: SInPalette,
    project: FloorPlanProject,
    wall: WallSegment,
    bleConnected: Boolean,
    singleShotBusy: Boolean,
    continuousMode: Boolean,
    liveMm: Int?,
    boldrKeepOrtho: Boolean,
    boldrAutoAdvance: Boolean,
    flipEdgeAnchor: Boolean,
    onUpdateProject: (FloorPlanProject) -> Unit,
    onApplyManualWallLength: (String, Int) -> Unit,
    onFlipEdgeAnchor: () -> Unit,
    onToggleBoldrKeepOrtho: () -> Unit,
    onToggleBoldrAutoAdvance: () -> Unit,
    onTriggerMeasure: () -> Unit,
    onToggleContinuous: () -> Unit,
    onTakeLive: () -> Unit,
    onSetLaserTarget: (LaserTarget) -> Unit,
    onDeleteWall: () -> Unit,
    onClose: () -> Unit
) {
    val wallIndex = project.walls.indexOfFirst { it.id == wall.id } + 1
    val isLine = wall.isLineOnly

    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                val statusPrefix = if (wall.isMeasured) "✓ " else "~"
                Text(
                    if (isLine) "${statusPrefix}L$wallIndex · ${wall.lengthMm}MM · LINE"
                    else "${statusPrefix}W$wallIndex · ${wall.lengthMm}MM · T:${wall.thicknessMm}",
                    color = if (wall.isMeasured) p.okAccent else p.laserAccent,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.5.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    MicroIndexTag(if (flipEdgeAnchor) "MỐC←" else "MỐC→", false, p, onClick = onFlipEdgeAnchor)
                    MicroIndexTag(if (isLine) "→TƯỜNG" else "→LINE", false, p) {
                        onUpdateProject(project.copy(walls = project.walls.map {
                            if (it.id == wall.id) it.copy(
                                isLineOnly = !isLine,
                                thicknessMm = if (!isLine) 0 else 110,
                                openings = if (!isLine) emptyList() else it.openings
                            ) else it
                        }))
                    }
                    MicroIndexTag("XÓA", false, p, onClick = onDeleteWall)
                    MicroIndexTag("✕", true, p, onClick = onClose)
                }
            }
        }

        // BOLDR Direct Laser Action Row for Selected Wall
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (continuousMode) {
                    MicroIndexTag(
                        text = if (liveMm != null) "LẤY $liveMm MM → W$wallIndex" else "CHỜ LIVE...",
                        active = liveMm != null,
                        p = p,
                        accentActive = liveMm != null,
                        modifier = Modifier.weight(1.3f),
                        onClick = onTakeLive
                    )
                    MicroIndexTag("■ DỪNG", false, p, onClick = onToggleContinuous)
                } else {
                    MicroIndexTag(
                        text = if (singleShotBusy) "ĐANG ĐO..." else "ĐO 1 PHÁT → W$wallIndex",
                        active = true,
                        p = p,
                        accentActive = bleConnected,
                        modifier = Modifier.weight(1.3f),
                        onClick = onTriggerMeasure
                    )
                    MicroIndexTag("LIÊN TIẾP", false, p, onClick = onToggleContinuous)
                }
                MicroIndexTag(if (boldrKeepOrtho) "90°" else "TỰ DO", boldrKeepOrtho, p, onClick = onToggleBoldrKeepOrtho)
                MicroIndexTag(if (boldrAutoAdvance) "NEXT✓" else "NEXT", boldrAutoAdvance, p, onClick = onToggleBoldrAutoAdvance)
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                MicroMetricInput(
                    label = if (isLine) "DÀI NÉT LINE (MM)" else "DÀI TƯỜNG (MM)",
                    valueMm = wall.lengthMm,
                    p = p,
                    modifier = Modifier.weight(1.3f),
                    onSave = { onApplyManualWallLength(wall.id, it) },
                    onLaser = { onSetLaserTarget(LaserTarget.WallLength(wall.id)) }
                )
                if (!isLine) {
                    MicroMetricInput(
                        label = "DÀY TƯỜNG",
                        valueMm = wall.thicknessMm,
                        p = p,
                        modifier = Modifier.weight(0.85f),
                        onSave = { newT ->
                            onUpdateProject(project.copy(walls = project.walls.map { if (it.id == wall.id) it.copy(thicknessMm = newT.coerceIn(40, 600)) else it }))
                        },
                        onLaser = null
                    )
                }
            }
        }

        // Attach Window (CB / CC) or Door (CC) — only for solid walls
        if (!isLine) {
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MicroIndexTag("+ CỬA SỔ (CB / CC)", true, p, modifier = Modifier.weight(1f)) {
                        val op = WallOpening(
                            type = OpeningType.WINDOW,
                            offsetMm = (wall.lengthMm / 4).coerceAtLeast(200),
                            widthMm = 1200.coerceAtMost((wall.lengthMm - 200).coerceAtLeast(300)),
                            heightMm = 1400,
                            sillMm = 900
                        )
                        onUpdateProject(project.copy(walls = project.walls.map { if (it.id == wall.id) it.copy(openings = it.openings + op) else it }))
                    }
                    MicroIndexTag("+ CỬA ĐI (CC)", true, p, modifier = Modifier.weight(1f)) {
                        val op = WallOpening(
                            type = OpeningType.DOOR,
                            offsetMm = (wall.lengthMm / 4).coerceAtLeast(150),
                            widthMm = 900.coerceAtMost((wall.lengthMm - 200).coerceAtLeast(300)),
                            heightMm = 2200,
                            sillMm = 0
                        )
                        onUpdateProject(project.copy(walls = project.walls.map { if (it.id == wall.id) it.copy(openings = it.openings + op) else it }))
                    }
                }
            }
        }

        items(wall.openings, key = { it.id }) { op ->
            val isWin = op.type == OpeningType.WINDOW
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(p.inputBg)
                    .border(1.dp, if (isWin) p.windowColor else p.doorColor)
                    .padding(7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (isWin) "[CỬA SỔ] CB:${op.sillMm} · CC:${op.heightMm}" else "[CỬA ĐI] CC:${op.heightMm}",
                        color = if (isWin) p.windowColor else p.doorColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                    Text(
                        "[XÓA]",
                        color = p.laserAccent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable {
                            onUpdateProject(project.copy(walls = project.walls.map { w ->
                                if (w.id == wall.id) w.copy(openings = w.openings.filterNot { it.id == op.id }) else w
                            }))
                        }
                    )
                }

                fun updateOp(fn: (WallOpening) -> WallOpening) {
                    onUpdateProject(project.copy(walls = project.walls.map { w ->
                        if (w.id == wall.id) w.copy(openings = w.openings.map { if (it.id == op.id) fn(it) else it }) else w
                    }))
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (isWin) {
                        MicroMetricInput(
                            label = "CB · CAO BỆ",
                            valueMm = op.sillMm,
                            p = p,
                            modifier = Modifier.weight(1f),
                            onSave = { updateOp { o -> o.copy(sillMm = it) } },
                            onLaser = { onSetLaserTarget(LaserTarget.OpeningCB(wall.id, op.id)) }
                        )
                    }
                    MicroMetricInput(
                        label = "CC · CAO CỬA",
                        valueMm = op.heightMm,
                        p = p,
                        modifier = Modifier.weight(1f),
                        onSave = { updateOp { o -> o.copy(heightMm = it) } },
                        onLaser = { onSetLaserTarget(LaserTarget.OpeningCC(wall.id, op.id)) }
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MicroMetricInput(
                        label = "RỘNG CỬA",
                        valueMm = op.widthMm,
                        p = p,
                        modifier = Modifier.weight(1f),
                        onSave = { updateOp { o -> o.copy(widthMm = it) } },
                        onLaser = { onSetLaserTarget(LaserTarget.OpeningWidth(wall.id, op.id)) }
                    )
                    MicroMetricInput(
                        label = "CÁCH GÓC",
                        valueMm = op.offsetMm,
                        p = p,
                        modifier = Modifier.weight(1f),
                        onSave = { updateOp { o -> o.copy(offsetMm = it) } },
                        onLaser = { onSetLaserTarget(LaserTarget.OpeningOffset(wall.id, op.id)) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BeamInspector(
    p: SInPalette,
    project: FloorPlanProject,
    beam: BeamElement,
    onUpdateProject: (FloorPlanProject) -> Unit,
    onSetLaserTarget: (LaserTarget) -> Unit,
    onDeleteBeam: () -> Unit,
    onClose: () -> Unit
) {
    fun updateBeam(fn: (BeamElement) -> BeamElement) {
        onUpdateProject(project.copy(beams = project.beams.map { if (it.id == beam.id) fn(it) else it }))
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("BEAM · CD:${beam.bottomHeightMm} · R:${beam.widthMm} · ${beam.angleDeg.roundToInt()}°", color = p.beamStroke, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    MicroIndexTag("XÓA", false, p, onClick = onDeleteBeam)
                    MicroIndexTag("✕", true, p, onClick = onClose)
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                MicroMetricInput(
                    label = "CD · ĐẤT → ĐÁY DẦM",
                    valueMm = beam.bottomHeightMm,
                    p = p,
                    modifier = Modifier.weight(1.1f),
                    onSave = { updateBeam { b -> b.copy(bottomHeightMm = it) } },
                    onLaser = { onSetLaserTarget(LaserTarget.BeamCD(beam.id)) }
                )
                MicroMetricInput(
                    label = "RỘNG DẦM",
                    valueMm = beam.widthMm,
                    p = p,
                    modifier = Modifier.weight(0.9f),
                    onSave = { updateBeam { b -> b.copy(widthMm = it) } },
                    onLaser = { onSetLaserTarget(LaserTarget.BeamWidth(beam.id)) }
                )
            }
        }

        item {
            MicroMetricInput(
                label = "CHIỀU DÀI DẦM (MM)",
                valueMm = beam.lengthMm,
                p = p,
                modifier = Modifier.fillMaxWidth(),
                onSave = { updateBeam { b -> b.copy(lengthMm = it) } },
                onLaser = { onSetLaserTarget(LaserTarget.BeamLength(beam.id)) }
            )
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(p.inputBg)
                    .border(1.dp, p.border)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("ROTATE: ${beam.angleDeg.roundToInt()}°", color = p.ink, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        listOf(0f to "0°", 45f to "45°", 90f to "90°", 135f to "135°").forEach { (deg, l) ->
                            MicroIndexTag(l, beam.angleDeg.roundToInt() == deg.roundToInt(), p) {
                                updateBeam { it.copy(angleDeg = deg) }
                            }
                        }
                    }
                }
                Slider(
                    value = beam.angleDeg.coerceIn(-180f, 180f),
                    onValueChange = { updateBeam { b -> b.copy(angleDeg = it) } },
                    valueRange = -180f..180f,
                    colors = SliderDefaults.colors(thumbColor = p.ink, activeTrackColor = p.ink, inactiveTrackColor = p.border)
                )
                Text("KÉO TRỰC TIẾP TRÊN MẶT BẰNG ĐỂ DI CHUYỂN VỊ TRÍ DẦM", color = p.inkMuted, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

// =========================================================================
// TAB B1: BLE TELEMETRY & SKETCHUP BRIDGE
// =========================================================================
@Composable
private fun LaserAndSketchUpTab(
    p: SInPalette,
    bleConnected: Boolean,
    bleDeviceName: String,
    bleStatus: String,
    bleScanning: Boolean,
    scannedDevices: List<ScannedLaserDevice>,
    showAllBle: Boolean,
    totalBleSeen: Int,
    lastMm: Int?,
    liveMm: Int?,
    continuousMode: Boolean,
    singleShotBusy: Boolean,
    laserOn: Boolean,
    voiceEnabled: Boolean,
    voiceStyle: String,
    voiceUnit: Boolean,
    basisMode: String,
    rawStatusHex: String,
    pcHost: String,
    pushSingleToPc: Boolean,
    pcOnline: Boolean,
    pcStatus: String,
    toastMsg: String,
    onScanBle: () -> Unit,
    onToggleShowAllBle: () -> Unit,
    onOpenBleAppSettings: () -> Unit,
    onConnectBle: (String) -> Unit,
    onReconnectBle: () -> Unit,
    onDisconnectBle: () -> Unit,
    onTriggerMeasure: () -> Unit,
    onToggleContinuous: () -> Unit,
    onTakeLive: () -> Unit,
    onLaserOn: () -> Unit,
    onLaserOff: () -> Unit,
    onToggleVoice: (Boolean) -> Unit,
    onToggleVoiceUnit: (Boolean) -> Unit,
    onSetVoiceStyle: (String) -> Unit,
    onTestVoice: () -> Unit,
    onToggleBasisInvert: () -> Unit,
    onQueryState: () -> Unit,
    onPcHostChange: (String) -> Unit,
    onPushSingleToggle: (Boolean) -> Unit,
    onDiscoverPc: () -> Unit,
    onPingPc: () -> Unit,
    onPushPlanToSketchUp: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            MicroSectionRule("SI-01", "NF-274S Bluetooth LE", p)
            Column(modifier = Modifier.fillMaxWidth().background(p.surface).border(1.dp, p.border).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (bleConnected) "[x] CONNECTED: $bleDeviceName" else "[ ] $bleStatus",
                            color = if (bleConnected) p.ink else p.inkMuted,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.5.sp
                        )
                    }
                    if (bleConnected) {
                        MicroIndexTag("NGẮT", false, p, onClick = onDisconnectBle)
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            MicroIndexTag(if (bleScanning) "SCAN..." else "QUÉT", true, p, onClick = onScanBle)
                            MicroIndexTag("NỐI LẠI", false, p, onClick = onReconnectBle)
                        }
                    }
                }

                if (!bleConnected) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MicroIndexTag(
                            text = if (showAllBle) "[x] TẤT CẢ BLE ($totalBleSeen)" else "[ ] TẤT CẢ BLE ($totalBleSeen)",
                            active = showAllBle,
                            p = p,
                            onClick = onToggleShowAllBle
                        )
                        MicroIndexTag(
                            text = "QUYỀN APP",
                            active = false,
                            p = p,
                            onClick = onOpenBleAppSettings
                        )
                    }
                }

                if (!bleConnected && scannedDevices.isNotEmpty()) {
                    scannedDevices.forEach { d ->
                        val rssiLabel = if (d.rssi != 0) " · ${d.rssi}dBm" else ""
                        val tag = if (d.isLaserMatch) "[NF27] " else ""
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(p.inputBg)
                                .border(1.dp, if (d.isLaserMatch) p.laserAccent else p.borderStrong)
                                .clickable { onConnectBle(d.address) }
                                .padding(9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "$tag${d.name} · ${d.address}$rssiLabel",
                                color = p.ink,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("CONNECT →", color = p.ink, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                    }
                }

                Box(modifier = Modifier.fillMaxWidth().background(p.inputBg).border(1.dp, if (continuousMode) p.laserAccent else p.border).padding(10.dp)) {
                    val displayMm = if (continuousMode) liveMm else lastMm
                    Column {
                        Text(
                            if (displayMm == null) (if (continuousMode) "... mm" else "--- mm") else "$displayMm mm",
                            color = if (continuousMode) p.laserAccent else p.ink,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            if (displayMm == null) (if (continuousMode) "[LIVE · CHỈ HIỂN THỊ · CHƯA LẤY VÀO BẢN VẼ]" else "0.000 M  |  0.0 CM")
                            else "${String.format(Locale.US, "%.3f", displayMm / 1000.0)} M  |  ${String.format(Locale.US, "%.1f", displayMm / 10.0)} CM" +
                                if (continuousMode) "  ·  [LIVE · BẤM LẤY SỐ ĐO ĐỂ CHỐT]" else "",
                            color = p.inkMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val bLabel = when (basisMode) {
                                "rear" -> "MỐC: ĐUÔI THƯỚC ⇥"
                                "front" -> "MỐC: ⇤ ĐẦU THƯỚC"
                                else -> "MỐC: CHƯA RÕ"
                            }
                            MicroIndexTag(bLabel, basisMode == "rear", p, onClick = onToggleBasisInvert)
                            Text(
                                "$rawStatusHex ↻",
                                color = p.inkMuted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.clickable { onQueryState() }
                            )
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MicroIndexTag(
                        text = if (singleShotBusy) "ĐANG ĐO 1 PHÁT..." else "ĐO 1 PHÁT · TỰ TẮT",
                        active = true,
                        p = p,
                        accentActive = singleShotBusy,
                        modifier = Modifier.weight(1.25f),
                        onClick = onTriggerMeasure
                    )
                    MicroIndexTag(
                        text = if (continuousMode || laserOn) "TẮT LASER" else "BẬT TIA NGẮM",
                        active = continuousMode || laserOn,
                        p = p,
                        modifier = Modifier.weight(0.95f),
                        onClick = onLaserOn
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MicroIndexTag(
                        text = if (continuousMode) "■ DỪNG LIÊN TIẾP" else "ĐO LIÊN TIẾP",
                        active = continuousMode,
                        p = p,
                        accentActive = continuousMode,
                        modifier = Modifier.weight(1.1f),
                        onClick = onToggleContinuous
                    )
                    MicroIndexTag(
                        text = if (continuousMode && liveMm != null) "LẤY $liveMm MM" else "LẤY SỐ ĐO",
                        active = continuousMode && liveMm != null,
                        p = p,
                        accentActive = continuousMode && liveMm != null,
                        modifier = Modifier.weight(1f),
                        onClick = onTakeLive
                    )
                }

                MicroStatusBracket("ĐỌC TIẾNG VIỆT (NGỌC HUYỀN 2.0 · MIỀN BẮC)", voiceEnabled, p) { onToggleVoice(!voiceEnabled) }
                MicroStatusBracket("ĐUÔI MM (MI-LI-MÉT)", voiceUnit, p) { onToggleVoiceUnit(!voiceUnit) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MicroIndexTag("MM", voiceStyle == "mm", p, modifier = Modifier.weight(0.75f)) { onSetVoiceStyle("mm") }
                    MicroIndexTag("TỰ NHIÊN", voiceStyle == "natural", p, modifier = Modifier.weight(1f)) { onSetVoiceStyle("natural") }
                    MicroIndexTag("THẬP PHÂN", voiceStyle == "decimal", p, modifier = Modifier.weight(1f)) { onSetVoiceStyle("decimal") }
                    MicroIndexTag("🔊 THỬ", false, p, onClick = onTestVoice)
                }
            }
        }

        item {
            MicroSectionRule("SI-02", "SketchUp Wi-Fi Bridge", p)
            Column(modifier = Modifier.fillMaxWidth().background(p.surface).border(1.dp, p.border).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (pcOnline) "[x] $pcStatus" else "[ ] $pcStatus",
                    color = if (pcOnline) p.ink else p.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    MicroTextInput(value = pcHost, onValueChange = onPcHostChange, placeholder = "192.168.1.100:47835", p = p, modifier = Modifier.weight(1f))
                    MicroIndexTag("TÌM PC", true, p, onClick = onDiscoverPc)
                    MicroIndexTag("PING", false, p, onClick = onPingPc)
                }
                MicroStatusBracket("TỰ ĐẨY SỐ ĐO VÀO VCB SKETCHUP", pushSingleToPc, p) { onPushSingleToggle(!pushSingleToPc) }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MicroIndexTag("ĐẨY 3D → SKETCHUP", true, p, accentActive = true, modifier = Modifier.weight(1f)) { onPushPlanToSketchUp("3d") }
                    MicroIndexTag("ĐẨY 2D → SKETCHUP", true, p, modifier = Modifier.weight(1f)) { onPushPlanToSketchUp("2d") }
                }
            }
        }

        item {
            Text(toastMsg, color = p.inkMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

// =========================================================================
// TAB C1: 2-LEVEL PROJECT MANAGER + PC↔ANDROID SYNC + DRIVE + GITHUB OTA
// =========================================================================
@Composable
private fun DriveAndProjectsTab(
    p: SInPalette,
    activeProjectId: String,
    surveyProjects: List<SurveyProject>,
    allDrawings: List<FloorPlanProject>,
    pcOnline: Boolean,
    pcHost: String,
    googleAccount: GoogleAccountState,
    driveFiles: List<DriveFileSummary>,
    cloudStatus: String,
    githubRepo: String,
    updateInfo: GitHubReleaseInfo?,
    updateStatus: String,
    updateProgress: Int,
    toastMsg: String,
    onSwitchDrawing: (String) -> Unit,
    onCreateSurveyProject: (String) -> Unit,
    onRenameSurveyProject: (String, String) -> Unit,
    onToggleSurveyProjectLock: (String) -> Unit,
    onDeleteSurveyProject: (String) -> Unit,
    onCreateDrawingInProject: (String, String) -> Unit,
    onToggleDrawingLock: (String) -> Unit,
    onDeleteDrawing: (String) -> Unit,
    onSyncWorkspaceWithPc: () -> Unit,
    onGoogleSignIn: (String, String, String) -> Unit,
    onGoogleSignOut: () -> Unit,
    onToggleAutoSync: (Boolean) -> Unit,
    onSyncDriveNow: () -> Unit,
    onLoadDriveList: () -> Unit,
    onRestoreDriveFile: (String) -> Unit,
    onGithubRepoChange: (String) -> Unit,
    onCheckGitHubUpdate: () -> Unit,
    onInstallGitHubUpdate: () -> Unit
) {
    var emailTxt by remember(googleAccount.email) { mutableStateOf(googleAccount.email.ifBlank { GoogleDriveSyncManager.DEFAULT_EMAIL }) }
    var passwordTxt by remember { mutableStateOf(GoogleDriveSyncManager.DEFAULT_PASSWORD) }
    var showPwd by remember { mutableStateOf(false) }
    var scriptUrlTxt by remember(googleAccount.scriptUrl) { mutableStateOf(googleAccount.scriptUrl.ifBlank { GoogleDriveSyncManager.DEFAULT_SCRIPT_URL }) }
    var showAdvancedScript by remember { mutableStateOf(false) }

    var newSurveyProjName by remember { mutableStateOf("") }
    val expandedProjIds = remember { mutableStateMapOf<String, Boolean>() }
    val newDrawingInputs = remember { mutableStateMapOf<String, String>() }

    // Active parent project auto-expanded
    val activeParentId = allDrawings.find { it.id == activeProjectId }?.projectId
    LaunchedEffect(activeParentId) {
        if (activeParentId != null) expandedProjIds[activeParentId] = true
    }

    // Confirmation & Rename Dialogs
    var renamingProj by remember { mutableStateOf<SurveyProject?>(null) }
    var confirmDeleteProj by remember { mutableStateOf<SurveyProject?>(null) }
    var confirmDeleteDrawing by remember { mutableStateOf<FloorPlanProject?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // === SI-03: 2-LEVEL PROJECT MANAGER + PC ↔ ANDROID SYNC ===
        item {
            MicroSectionRule("SI-03", "Quản lý Dự án & Đồng bộ PC ↔ Android", p)
            Column(
                modifier = Modifier.fillMaxWidth().background(p.surface).border(1.dp, p.border).padding(9.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${surveyProjects.size} DỰ ÁN · ${allDrawings.size} BẢN VẼ",
                        color = p.ink,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                    Text(
                        cloudStatus,
                        color = p.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                }

                // Sync PC ↔ Android + Drive row
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MicroIndexTag(
                        text = if (pcOnline) "⇄ ĐỒNG BỘ PC ✓" else "⇄ ĐỒNG BỘ PC",
                        active = true,
                        p = p,
                        accentActive = pcOnline,
                        modifier = Modifier.weight(1.15f),
                        onClick = onSyncWorkspaceWithPc
                    )
                    MicroIndexTag(
                        text = "☁ SAO LƯU DRIVE",
                        active = false,
                        p = p,
                        modifier = Modifier.weight(1f),
                        onClick = onSyncDriveNow
                    )
                }
                if (pcHost.isNotBlank()) {
                    Text(
                        "PC BRIDGE: $pcHost (${if (pcOnline) "ONLINE · TỰ ĐỘNG ĐỒNG BỘ" else "CHỜ KẾT NỐI"})",
                        color = p.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp
                    )
                }

                // Create new Survey Project
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    MicroTextInput(
                        value = newSurveyProjName,
                        onValueChange = { newSurveyProjName = it },
                        placeholder = "TÊN DỰ ÁN MỚI (VD: BIỆT THỰ ANH NAM)...",
                        p = p,
                        modifier = Modifier.weight(1f)
                    )
                    MicroIndexTag("+ DỰ ÁN", true, p) {
                        onCreateSurveyProject(newSurveyProjName.trim())
                        newSurveyProjName = ""
                    }
                }

                // Project Accordion Cards
                surveyProjects.forEachIndexed { pIdx, sp ->
                    val children = allDrawings.filter { it.projectId == sp.id }
                    val isExp = expandedProjIds[sp.id] ?: (sp.id == activeParentId || pIdx == 0)
                    val hasLockedChild = children.any { it.locked }
                    val canDeleteProj = !sp.locked && !hasLockedChild && surveyProjects.size > 1

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(p.inputBg)
                            .border(1.dp, if (sp.id == activeParentId) p.borderStrong else p.border)
                    ) {
                        // Project Header Row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (sp.id == activeParentId) p.surface else p.inputBg)
                                .clickable { expandedProjIds[sp.id] = !isExp }
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${if (isExp) "▾" else "▸"} ${if (sp.locked) "🔒 " else ""}${sp.name}",
                                    color = p.ink,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "P0${pIdx + 1} · ${children.size} BẢN VẼ${if (sp.locked) " · ĐÃ KHÓA CHỐNG XÓA" else if (hasLockedChild) " · CÓ BẢN VẼ KHÓA" else ""}",
                                    color = if (sp.locked) p.warnAccent else p.inkMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.5.sp
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                                MicroCompactTag(
                                    text = if (sp.locked) "🔒" else "🔓",
                                    active = sp.locked,
                                    p = p,
                                    accentActive = sp.locked
                                ) { onToggleSurveyProjectLock(sp.id) }
                                MicroCompactTag("✎", false, p) { renamingProj = sp }
                                MicroCompactTag(
                                    text = "✕",
                                    active = false,
                                    p = p
                                ) {
                                    if (!canDeleteProj) {
                                        onDeleteSurveyProject(sp.id) // triggers lock/min toast
                                    } else {
                                        confirmDeleteProj = sp
                                    }
                                }
                            }
                        }

                        // Expanded Drawings List inside this Project
                        if (isExp) {
                            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.border))
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(7.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                // Add new drawing inside this project
                                val drawInput = newDrawingInputs[sp.id] ?: ""
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    MicroTextInput(
                                        value = drawInput,
                                        onValueChange = { newDrawingInputs[sp.id] = it },
                                        placeholder = "Thêm bản vẽ vào '${sp.name}'...",
                                        p = p,
                                        modifier = Modifier.weight(1f)
                                    )
                                    MicroCompactTag("+ BẢN VẼ", true, p) {
                                        onCreateDrawingInProject(sp.id, drawInput.trim())
                                        newDrawingInputs[sp.id] = ""
                                    }
                                }

                                if (children.isEmpty()) {
                                    Text(
                                        "Chưa có bản vẽ nào — bấm [+ BẢN VẼ] ở trên.",
                                        color = p.inkMuted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp
                                    )
                                } else {
                                    children.forEachIndexed { dIdx, dr ->
                                        val isCur = dr.id == activeProjectId
                                        val effectiveLocked = dr.locked || sp.locked
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(if (isCur) p.activeFill else p.bg)
                                                .border(1.dp, if (isCur) p.activeFill else p.border)
                                                .clickable { onSwitchDrawing(dr.id) }
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    "${if (effectiveLocked) "🔒 " else ""}${dIdx + 1}. ${dr.name}",
                                                    color = if (isCur) p.activeInk else p.ink,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.5.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    "CT:${dr.ceilingHeightMm} · W:${dr.walls.size} · DẦM:${dr.beams.size} · ${String.format(Locale.US, "%.2f", dr.computeAreaSqm())}M²",
                                                    color = if (isCur) p.activeInk.copy(alpha = 0.78f) else p.inkMuted,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 9.5.sp
                                                )
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                                                MicroCompactTag(
                                                    text = if (dr.locked) "🔒" else "🔓",
                                                    active = dr.locked,
                                                    p = p,
                                                    accentActive = dr.locked
                                                ) { onToggleDrawingLock(dr.id) }
                                                MicroCompactTag("✕", false, p) {
                                                    if (effectiveLocked || allDrawings.size <= 1) {
                                                        onDeleteDrawing(dr.id) // triggers lock/min toast
                                                    } else {
                                                        confirmDeleteDrawing = dr
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // === SI-04: GOOGLE DRIVE CONTINUOUS BACKUP ===
        item {
            MicroSectionRule("SI-04", "Google Drive Continuous Backup", p)
            Column(modifier = Modifier.fillMaxWidth().background(p.surface).border(1.dp, p.border).padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                if (googleAccount.signedIn) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(googleAccount.displayName.ifBlank { "GOOGLE ACCOUNT" }, color = p.ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(googleAccount.email, color = p.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                        MicroIndexTag("SIGN OUT", false, p, onClick = onGoogleSignOut)
                    }
                    MicroStatusBracket("TỰ ĐỘNG SAO LƯU LIÊN TỤC LÊN DRIVE", googleAccount.autoSyncEnabled, p) { onToggleAutoSync(!googleAccount.autoSyncEnabled) }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        MicroIndexTag("SAO LƯU NGAY", true, p, modifier = Modifier.weight(1f), onClick = onSyncDriveNow)
                        MicroIndexTag("TẢI TỪ DRIVE", false, p, modifier = Modifier.weight(1f), onClick = onLoadDriveList)
                    }
                    if (driveFiles.isNotEmpty()) {
                        driveFiles.forEach { df ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(p.inputBg)
                                    .border(1.dp, p.border)
                                    .clickable { onRestoreDriveFile(df.id) }
                                    .padding(8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(df.name, color = p.ink, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("RESTORE ↓", color = p.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 10.sp)
                            }
                        }
                    }
                } else {
                    Text(
                        "ĐĂNG NHẬP EMAIL GOOGLE + MẬT KHẨU SAO LƯU ĐỂ TỰ ĐỘNG ĐỒNG BỘ DỰ ÁN VÀO 'SIn Projects' TRÊN GOOGLE DRIVE.",
                        color = p.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                    MicroTextInput(value = emailTxt, onValueChange = { emailTxt = it }, placeholder = "EMAIL GOOGLE...", p = p)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        MicroTextInput(value = passwordTxt, onValueChange = { passwordTxt = it }, placeholder = "MẬT KHẨU SAO LƯU...", p = p, isPassword = !showPwd, modifier = Modifier.weight(1f))
                        MicroIndexTag(if (showPwd) "ẨN" else "HIỆN", false, p) { showPwd = !showPwd }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        MicroIndexTag("ĐĂNG NHẬP DRIVE", true, p, accentActive = true, modifier = Modifier.weight(1.25f)) {
                            onGoogleSignIn(scriptUrlTxt, emailTxt, passwordTxt)
                        }
                        MicroIndexTag("SYNC PC DRIVE", false, p, modifier = Modifier.weight(1f), onClick = onSyncWorkspaceWithPc)
                    }
                    MicroStatusBracket("TÙY CHỈNH LINK SCRIPT (ĐÃ GẮN SẴN)", showAdvancedScript, p) { showAdvancedScript = !showAdvancedScript }
                    if (showAdvancedScript) {
                        MicroTextInput(value = scriptUrlTxt, onValueChange = { scriptUrlTxt = it }, placeholder = "LINK APPS SCRIPT...", p = p)
                    }
                }
            }
        }

        // === SI-05: GITHUB OTA UPDATE ===
        item {
            MicroSectionRule("SI-05", "GitHub OTA Update", p)
            Column(
                modifier = Modifier.fillMaxWidth().background(p.surface).border(1.dp, p.border).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("VER: v${BuildConfig.VERSION_NAME}", color = p.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
                    MicroIndexTag("KIỂM TRA UPDATE", true, p, onClick = onCheckGitHubUpdate)
                }
                MicroTextInput(value = githubRepo, onValueChange = onGithubRepoChange, placeholder = "owner/repo (vd: doanlongarx/SIn)", p = p)
                Text(updateStatus, color = if (updateInfo?.hasUpdate == true) p.laserAccent else p.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                if (updateProgress in 0..100) {
                    LinearProgressIndicator(
                        progress = { updateProgress / 100f },
                        color = p.laserAccent,
                        trackColor = p.border,
                        modifier = Modifier.fillMaxWidth().height(4.dp)
                    )
                }
                if (updateInfo?.hasUpdate == true && updateInfo.downloadUrl.isNotBlank()) {
                    if (updateInfo.releaseNotes.isNotBlank()) {
                        Text(updateInfo.releaseNotes.take(260), color = p.ink, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp)
                    }
                    MicroIndexTag("TẢI & CÀI ĐẶT v${updateInfo.latestVersion} →", true, p, accentActive = true, modifier = Modifier.fillMaxWidth(), onClick = onInstallGitHubUpdate)
                }
            }
        }

        item { Text(toastMsg, color = p.inkMuted, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace) }
    }

    // Rename Survey Project Dialog
    renamingProj?.let { rp ->
        var editTxt by remember(rp.id) { mutableStateOf(rp.name) }
        AlertDialog(
            onDismissRequest = { renamingProj = null },
            containerColor = p.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("ĐỔI TÊN DỰ ÁN", color = p.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp) },
            text = { MicroTextInput(value = editTxt, onValueChange = { editTxt = it }, placeholder = "Tên dự án...", p = p) },
            confirmButton = {
                MicroIndexTag("LƯU", true, p) {
                    if (editTxt.isNotBlank()) onRenameSurveyProject(rp.id, editTxt.trim())
                    renamingProj = null
                }
            },
            dismissButton = { MicroIndexTag("HỦY", false, p) { renamingProj = null } }
        )
    }

    // Confirm Delete Survey Project Dialog
    confirmDeleteProj?.let { dp ->
        val cnt = allDrawings.count { it.projectId == dp.id }
        AlertDialog(
            onDismissRequest = { confirmDeleteProj = null },
            containerColor = p.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("XÓA DỰ ÁN?", color = p.laserAccent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp) },
            text = {
                Text(
                    "Xóa dự án '${dp.name}' cùng toàn bộ $cnt bản vẽ bên trong (và đồng bộ xóa sang PC)?",
                    color = p.ink, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp
                )
            },
            confirmButton = {
                MicroIndexTag("XÓA DỰ ÁN", true, p, accentActive = true) {
                    onDeleteSurveyProject(dp.id)
                    confirmDeleteProj = null
                }
            },
            dismissButton = { MicroIndexTag("HỦY", false, p) { confirmDeleteProj = null } }
        )
    }

    // Confirm Delete Single Drawing Dialog
    confirmDeleteDrawing?.let { dd ->
        AlertDialog(
            onDismissRequest = { confirmDeleteDrawing = null },
            containerColor = p.bg,
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("XÓA BẢN VẼ?", color = p.laserAccent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp) },
            text = {
                Text(
                    "Xóa bản vẽ lẻ '${dd.name}' khỏi dự án '${dd.projectName}'?",
                    color = p.ink, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp
                )
            },
            confirmButton = {
                MicroIndexTag("XÓA", true, p, accentActive = true) {
                    onDeleteDrawing(dd.id)
                    confirmDeleteDrawing = null
                }
            },
            dismissButton = { MicroIndexTag("HỦY", false, p) { confirmDeleteDrawing = null } }
        )
    }
}

@Composable
private fun MicroCompactTag(
    text: String,
    active: Boolean,
    p: SInPalette,
    modifier: Modifier = Modifier,
    accentActive: Boolean = false,
    onClick: () -> Unit
) {
    val bg = when {
        active && accentActive -> p.laserAccent
        active -> p.activeFill
        else -> p.inputBg
    }
    val fg = when {
        active && accentActive -> Color.White
        active -> p.activeInk
        else -> p.ink
    }
    val bdr = if (active) (if (accentActive) p.laserAccent else p.activeFill) else p.borderStrong
    Box(
        modifier = modifier
            .background(bg)
            .border(1.dp, bdr)
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// === SWISS MICROGRAPHICS INPUT PRIMITIVES ===
@Composable
private fun MicroSpecTag(text: String, p: SInPalette) {
    Box(
        modifier = Modifier
            .background(p.surface)
            .border(1.dp, p.border)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Text(text, color = p.ink, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MicroTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    p: SInPalette,
    modifier: Modifier = Modifier,
    numeric: Boolean = false,
    isPassword: Boolean = false
) {
    Box(
        modifier = modifier
            .background(p.inputBg)
            .border(1.dp, p.borderStrong)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        if (value.isEmpty()) {
            Text(placeholder, color = p.inkMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            cursorBrush = SolidColor(p.ink),
            visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = when {
                    numeric -> KeyboardType.Number
                    isPassword -> KeyboardType.Password
                    else -> KeyboardType.Text
                }
            ),
            textStyle = TextStyle(color = p.ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MicroMetricInput(
    label: String,
    valueMm: Int,
    p: SInPalette,
    modifier: Modifier = Modifier,
    onSave: (Int) -> Unit,
    onLaser: (() -> Unit)?
) {
    var txt by remember(valueMm) { mutableStateOf(valueMm.toString()) }
    Row(
        modifier = modifier
            .background(p.inputBg)
            .border(1.dp, p.borderStrong)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = p.inkMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            BasicTextField(
                value = txt,
                onValueChange = { s ->
                    val d = s.filter { it.isDigit() }
                    txt = d
                    d.toIntOrNull()?.let { if (it > 0) onSave(it) }
                },
                singleLine = true,
                cursorBrush = SolidColor(p.ink),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = TextStyle(color = p.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (onLaser != null) {
            MicroIndexTag("ĐO", true, p, accentActive = true, onClick = onLaser)
        }
    }
}
