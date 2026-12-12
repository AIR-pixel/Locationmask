package com.air.locspoof

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var map: MapView
    private lateinit var etSearch: EditText
    private lateinit var swEnable: MaterialSwitch
    private lateinit var tvState: TextView
    private lateinit var tvCoordSummary: TextView

    // 地图浮层控件
    private lateinit var btnMapModePin: TextView
    private lateinit var btnMapModeRoute: TextView
    private lateinit var btnLayerToggle: ImageButton
    private lateinit var btnJoystickFab: ImageButton
    private lateinit var btnSheetToggle: ImageButton
    private lateinit var sheetBody: View

    // 实时跑步 HUD
    private lateinit var hudRunning: View
    private lateinit var tvHudDist: TextView
    private lateinit var tvHudPace: TextView
    private lateinit var tvHudCadence: TextView
    private lateinit var tvHudTime: TextView
    private lateinit var btnHudPause: TextView
    private lateinit var pbHudProgress: ProgressBar

    // 标签
    private lateinit var tabLocation: TextView
    private lateinit var tabRoute: TextView
    private lateinit var tabReplay: TextView
    private lateinit var tabAdvanced: TextView
    private lateinit var panelLocation: View
    private lateinit var panelRoute: View
    private lateinit var panelReplay: View
    private lateinit var panelAdvanced: View

    // Tab 1: 单点定位
    private lateinit var etLat: EditText
    private lateinit var etLon: EditText
    private lateinit var etAcc: EditText
    private lateinit var etSpeed: EditText
    private lateinit var etAlt: EditText
    private lateinit var cgCoordSys: ChipGroup
    private lateinit var llExtraParams: View
    private lateinit var btnToggleParams: TextView
    private lateinit var tvFix: TextView
    private lateinit var tvFavHeader: TextView
    private lateinit var llFavs: LinearLayout
    private lateinit var llCities: LinearLayout

    // Tab 2: 路线 / 运动
    private lateinit var llTrackTuner: View
    private lateinit var tvTrackAngle: TextView
    private lateinit var btnTrackDir: TextView
    private lateinit var sliderTrackAngle: Slider
    private lateinit var sliderTrackLen: Slider
    private lateinit var tvRouteSummary: TextView
    private lateinit var cgGoal: ChipGroup
    private lateinit var tvPaceReadout: TextView
    private lateinit var sliderSpeed: Slider
    private lateinit var chipSmooth: Chip
    private lateinit var chipRealistic: Chip
    private lateinit var chipAutoStep: Chip
    private lateinit var btnRoutePause: TextView

    // Tab 3: 录制 · 重演
    private lateinit var tvRecStatus: TextView
    private lateinit var tvReplaySummary: TextView
    private lateinit var cgReplayMode: ChipGroup
    private lateinit var cgReplaySpeed: ChipGroup
    private lateinit var cgReplayGoal: ChipGroup
    private lateinit var btnRecStart: TextView
    private lateinit var btnRecStop: TextView
    private lateinit var btnReplayStart: TextView
    private lateinit var btnReplayPause: TextView
    private lateinit var btnReplayStop: TextView

    // Tab 4: 防线与诊断
    private lateinit var swJitter: MaterialSwitch
    private lateinit var swStepSync: MaterialSwitch
    private lateinit var swHideSelf: MaterialSwitch
    private lateinit var swJoystick: MaterialSwitch
    private lateinit var rgWifiMode: RadioGroup
    private lateinit var etCompatPkgs: EditText
    private lateinit var tvStatus: TextView

    private var marker: Marker? = null
    private var routeLine: Polyline? = null
    private val routeMarkers = mutableListOf<Marker>()
    private val routePoints = mutableListOf<GpxCodec.Waypoint>()

    // 400m 操场生成器状态
    private var trackCenter: Pair<Double, Double>? = null
    private var trackCcw = true

    private var mapRouteMode = false
    private var satelliteLayer = false
    private var sheetExpanded = true
    private var suppressSwitch = false
    private var suppressJoySwitch = false

    /** 轨迹库中当前选中的轨迹（重演用）。 */
    private var selectedTraceId: String? = null
    private var selectedTraceName: String = ""

    /** 最近一次启动的是重演（true）还是合成路线模拟（false），用于遥测来源区分。 */
    private var lastActiveWasReplay = false

    private val bgExec = Executors.newSingleThreadExecutor()
    private val REQ_LOC = 1001
    private val REQ_NOTIF = 1002
    private val REQ_REC = 1003

    private val amapStreet = object : OnlineTileSourceBase(
        "AMapStreet", 3, 18, 256, "",
        arrayOf("https://webrd01.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8"),
        "© AutoNavi",
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl&x=$x&y=$y&z=$z"
        }
    }

    /** 在线卫星影像图层（对齐跑道线时比标准地图清楚，无需 API Key）。 */
    private val amapSatellite = object : OnlineTileSourceBase(
        "AMapSat", 3, 18, 256, "",
        arrayOf("https://webst01.is.autonavi.com/appmaptile?style=6"),
        "© AutoNavi Satellite",
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl&x=$x&y=$y&z=$z"
        }
    }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                RouteService.ACTION_UPDATE -> handleRouteUpdate(intent)
                TraceRecorder.ACTION_UPDATE -> handleRecorderUpdate(intent)
                ReplayService.ACTION_ERROR -> {
                    val msg = intent.getStringExtra(ReplayService.EXTRA_MESSAGE) ?: "重演失败"
                    toast(msg)
                    tvRecStatus.text = msg
                }
                JoystickService.ACTION_POS -> {
                    val lat = intent.getDoubleExtra(JoystickService.EXTRA_LAT, 0.0)
                    val lon = intent.getDoubleExtra(JoystickService.EXTRA_LON, 0.0)
                    if (lat != 0.0 || lon != 0.0) {
                        etLat.setText(String.format(Locale.US, "%.6f", lat))
                        etLon.setText(String.format(Locale.US, "%.6f", lon))
                        dropMarker(lat, lon, pan = false)
                        refreshHeader()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().load(
            applicationContext,
            getSharedPreferences("osmdroid", MODE_PRIVATE),
        )
        Configuration.getInstance().userAgentValue = packageName

        setContentView(R.layout.activity_main)
        bindViews()
        setupMap()
        loadInitialState()
        populateCities()
        renderFavs()
        updatePaceReadout(sliderSpeed.value)
        refreshDiagnosticsAsync()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(RouteService.ACTION_UPDATE)
            addAction(TraceRecorder.ACTION_UPDATE)
            addAction(ReplayService.ACTION_ERROR)
            addAction(JoystickService.ACTION_POS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(serviceReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(serviceReceiver, filter)
        }
        syncJoystickSwitchUi()
        refreshHeader()
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(serviceReceiver) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            verifyLocation()
        }
        if (requestCode == REQ_REC) {
            val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (fine) {
                launchTraceRecorder()
            } else {
                toast("未授予定位权限，无法录制真实轨迹")
            }
        }
    }

    private fun bindViews() {
        map = findViewById(R.id.map)
        etSearch = findViewById(R.id.etSearch)
        swEnable = findViewById(R.id.swEnable)
        tvState = findViewById(R.id.tvState)
        tvCoordSummary = findViewById(R.id.tvCoordSummary)

        btnMapModePin = findViewById(R.id.btnMapModePin)
        btnMapModeRoute = findViewById(R.id.btnMapModeRoute)
        btnLayerToggle = findViewById(R.id.btnLayerToggle)
        btnJoystickFab = findViewById(R.id.btnJoystickFab)
        btnSheetToggle = findViewById(R.id.btnSheetToggle)
        sheetBody = findViewById(R.id.sheetBody)

        hudRunning = findViewById(R.id.hudRunning)
        tvHudDist = findViewById(R.id.tvHudDist)
        tvHudPace = findViewById(R.id.tvHudPace)
        tvHudCadence = findViewById(R.id.tvHudCadence)
        tvHudTime = findViewById(R.id.tvHudTime)
        btnHudPause = findViewById(R.id.btnHudPause)
        pbHudProgress = findViewById(R.id.pbHudProgress)

        tabLocation = findViewById(R.id.tabLocation)
        tabRoute = findViewById(R.id.tabRoute)
        tabReplay = findViewById(R.id.tabReplay)
        tabAdvanced = findViewById(R.id.tabAdvanced)
        panelLocation = findViewById(R.id.panelLocation)
        panelRoute = findViewById(R.id.panelRoute)
        panelReplay = findViewById(R.id.panelReplay)
        panelAdvanced = findViewById(R.id.panelAdvanced)

        etLat = findViewById(R.id.etLat)
        etLon = findViewById(R.id.etLon)
        etAcc = findViewById(R.id.etAcc)
        etSpeed = findViewById(R.id.etSpeed)
        etAlt = findViewById(R.id.etAlt)
        cgCoordSys = findViewById(R.id.cgCoordSys)
        llExtraParams = findViewById(R.id.llExtraParams)
        btnToggleParams = findViewById(R.id.btnToggleParams)
        tvFix = findViewById(R.id.tvFix)
        tvFavHeader = findViewById(R.id.tvFavHeader)
        llFavs = findViewById(R.id.llFavs)
        llCities = findViewById(R.id.llCities)

        llTrackTuner = findViewById(R.id.llTrackTuner)
        tvTrackAngle = findViewById(R.id.tvTrackAngle)
        btnTrackDir = findViewById(R.id.btnTrackDir)
        sliderTrackAngle = findViewById(R.id.sliderTrackAngle)
        sliderTrackLen = findViewById(R.id.sliderTrackLen)
        tvRouteSummary = findViewById(R.id.tvRouteSummary)
        cgGoal = findViewById(R.id.cgGoal)
        tvPaceReadout = findViewById(R.id.tvPaceReadout)
        sliderSpeed = findViewById(R.id.sliderSpeed)
        chipSmooth = findViewById(R.id.chipSmooth)
        chipRealistic = findViewById(R.id.chipRealistic)
        chipAutoStep = findViewById(R.id.chipAutoStep)
        btnRoutePause = findViewById(R.id.btnRoutePause)

        tvRecStatus = findViewById(R.id.tvRecStatus)
        tvReplaySummary = findViewById(R.id.tvReplaySummary)
        cgReplayMode = findViewById(R.id.cgReplayMode)
        cgReplaySpeed = findViewById(R.id.cgReplaySpeed)
        cgReplayGoal = findViewById(R.id.cgReplayGoal)
        btnRecStart = findViewById(R.id.btnRecStart)
        btnRecStop = findViewById(R.id.btnRecStop)
        btnReplayStart = findViewById(R.id.btnReplayStart)
        btnReplayPause = findViewById(R.id.btnReplayPause)
        btnReplayStop = findViewById(R.id.btnReplayStop)

        swJitter = findViewById(R.id.swJitter)
        swStepSync = findViewById(R.id.swStepSync)
        swHideSelf = findViewById(R.id.swHideSelf)
        swJoystick = findViewById(R.id.swJoystick)
        rgWifiMode = findViewById(R.id.rgWifiMode)
        etCompatPkgs = findViewById(R.id.etCompatPkgs)
        tvStatus = findViewById(R.id.tvStatus)

        // 搜索框
        findViewById<View>(R.id.btnSearchGo).setOnClickListener { runPlaceSearch() }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                runPlaceSearch()
                true
            } else false
        }

        // 地图工具栏
        btnMapModePin.setOnClickListener { setMapMode(route = false) }
        btnMapModeRoute.setOnClickListener { setMapMode(route = true) }
        btnLayerToggle.setOnClickListener { toggleMapLayer() }
        btnJoystickFab.setOnClickListener { toggleJoystick(!JoystickService.isRunning) }
        findViewById<View>(R.id.btnQuickVerify).setOnClickListener {
            selectTab(0)
            setSheetExpanded(true)
            verifyLocation()
        }
        btnSheetToggle.setOnClickListener { setSheetExpanded(!sheetExpanded) }
        findViewById<View>(R.id.sheetHandleArea).setOnClickListener { setSheetExpanded(!sheetExpanded) }

        // HUD 控制
        btnHudPause.setOnClickListener {
            if (ReplayService.isRunning) ReplayService.togglePause(this)
            else RouteService.togglePause(this)
        }
        findViewById<View>(R.id.btnHudStop).setOnClickListener {
            if (ReplayService.isRunning) stopTraceReplay() else stopRoutePlayback()
        }

        // 标签切换
        tabLocation.setOnClickListener {
            selectTab(0)
            setSheetExpanded(true)
        }
        tabRoute.setOnClickListener {
            selectTab(1)
            setSheetExpanded(true)
            setMapMode(route = true)
        }
        tabReplay.setOnClickListener {
            selectTab(2)
            setSheetExpanded(true)
            refreshReplaySummary()
        }
        tabAdvanced.setOnClickListener {
            selectTab(3)
            setSheetExpanded(true)
            refreshDiagnosticsAsync()
        }

        // Tab 1 操作
        findViewById<View>(R.id.btnSave).setOnClickListener { saveLocation(showToast = true) }
        findViewById<View>(R.id.btnRestore).setOnClickListener { restoreReal() }
        findViewById<View>(R.id.btnPaste).setOnClickListener { pasteFromClipboard() }
        findViewById<View>(R.id.btnFav).setOnClickListener { promptAddFav() }
        btnToggleParams.setOnClickListener {
            val show = llExtraParams.visibility != View.VISIBLE
            llExtraParams.visibility = if (show) View.VISIBLE else View.GONE
            btnToggleParams.text = if (show) "收起 ▴" else "微调 ▾"
        }
        tvState.setOnClickListener { swEnable.isChecked = !swEnable.isChecked }
        swEnable.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (!checked) {
                if (RouteService.isRunning) RouteService.stop(this)
                if (ReplayService.isRunning) ReplayService.stop(this)
            }
            saveLocation(showToast = false)
            refreshHeader()
        }

        // Tab 2: 400m 标准操场生成器 + 配速与路线管理
        findViewById<View>(R.id.btnGenTrack400).setOnClickListener { generateTrackAtMapCenter() }
        findViewById<View>(R.id.btnTrackRecenter).setOnClickListener { generateTrackAtMapCenter() }
        btnTrackDir.setOnClickListener {
            trackCcw = !trackCcw
            btnTrackDir.text = if (trackCcw) "逆时针" else "顺时针"
            regenerateCurrentTrack()
        }
        sliderTrackAngle.addOnChangeListener { _, _, _ -> regenerateCurrentTrack() }
        sliderTrackLen.addOnChangeListener { _, _, _ -> regenerateCurrentTrack() }

        sliderSpeed.addOnChangeListener { _, value, _ ->
            updatePaceReadout(value)
            refreshRouteSummary()
        }
        cgGoal.setOnCheckedStateChangeListener { _, _ -> refreshRouteSummary() }
        chipSmooth.setOnCheckedChangeListener { _, _ ->
            if (routePoints.size >= 2) {
                redrawRouteOverlay(showAllMarkers = routePoints.size <= 20 && llTrackTuner.visibility != View.VISIBLE)
            }
        }
        findViewById<View>(R.id.btnSpdWalk).setOnClickListener { sliderSpeed.value = 1.4f }
        findViewById<View>(R.id.btnSpdJog).setOnClickListener { sliderSpeed.value = 2.8f }
        findViewById<View>(R.id.btnSpdCampus).setOnClickListener { sliderSpeed.value = 3.3f }
        findViewById<View>(R.id.btnSpdFast).setOnClickListener { sliderSpeed.value = 3.9f }
        findViewById<View>(R.id.btnSpdBike).setOnClickListener { sliderSpeed.value = 5.6f }

        findViewById<View>(R.id.btnRouteStart).setOnClickListener { startRoutePlayback() }
        btnRoutePause.setOnClickListener {
            if (RouteService.isRunning) RouteService.togglePause(this)
            else toast("当前未在运行路线模拟")
        }
        findViewById<View>(R.id.btnRouteStop).setOnClickListener { stopRoutePlayback() }
        findViewById<View>(R.id.btnRouteUndo).setOnClickListener {
            if (routePoints.isNotEmpty()) {
                routePoints.removeAt(routePoints.lastIndex)
                llTrackTuner.visibility = View.GONE
                redrawRouteOverlay()
                refreshRouteSummary()
            }
        }
        findViewById<View>(R.id.btnRouteClear).setOnClickListener {
            routePoints.clear()
            trackCenter = null
            llTrackTuner.visibility = View.GONE
            redrawRouteOverlay()
            refreshRouteSummary()
        }
        findViewById<View>(R.id.btnRouteSave).setOnClickListener { promptSaveRoute() }
        findViewById<View>(R.id.btnRouteLibrary).setOnClickListener { showRouteLibraryDialog() }
        findViewById<View>(R.id.btnGpxImport).setOnClickListener { importGpxFromClipboard() }
        findViewById<View>(R.id.btnGpxExport).setOnClickListener { exportGpxToClipboard() }

        // Tab 3: 录制 · 重演
        btnRecStart.setOnClickListener { startTraceRecording() }
        btnRecStop.setOnClickListener { stopTraceRecording() }
        findViewById<View>(R.id.btnTraceLibrary).setOnClickListener { showTraceLibraryDialog() }
        findViewById<View>(R.id.btnTraceRename).setOnClickListener { promptRenameTrace() }
        findViewById<View>(R.id.btnTraceDelete).setOnClickListener { promptDeleteTrace() }
        btnReplayStart.setOnClickListener { startTraceReplay() }
        btnReplayPause.setOnClickListener {
            if (ReplayService.isRunning) ReplayService.togglePause(this)
            else toast("当前未在重演")
        }
        btnReplayStop.setOnClickListener { stopTraceReplay() }

        // Tab 4: 防线与摇杆
        swJoystick.setOnCheckedChangeListener { _, checked ->
            if (suppressJoySwitch) return@setOnCheckedChangeListener
            toggleJoystick(checked)
        }
        findViewById<View>(R.id.btnSaveAdvanced).setOnClickListener { saveAdvancedSettings() }
    }

    private fun setSheetExpanded(expanded: Boolean) {
        sheetExpanded = expanded
        sheetBody.visibility = if (expanded) View.VISIBLE else View.GONE
        btnSheetToggle.rotation = if (expanded) 0f else 180f
    }

    private fun toggleMapLayer() {
        satelliteLayer = !satelliteLayer
        map.setTileSource(if (satelliteLayer) amapSatellite else amapStreet)
        map.invalidate()
        toast(if (satelliteLayer) "已切换：卫星影像（适合对齐跑道线）" else "已切换：标准地图")
    }

    private fun toggleJoystick(enable: Boolean) {
        if (enable) {
            if (!Settings.canDrawOverlays(this)) {
                syncJoystickSwitchUi()
                AlertDialog.Builder(this)
                    .setTitle("需要悬浮窗权限")
                    .setMessage("开启悬浮虚拟摇杆需要授予「显示在其他应用上层」权限，是否前往设置？")
                    .setPositiveButton("去开启") { _, _ ->
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName"),
                            )
                        )
                    }
                    .setNegativeButton("取消", null)
                    .show()
                return
            }
            JoystickService.start(this)
            toast("悬浮虚拟摇杆已开启")
        } else {
            JoystickService.stop(this)
            toast("悬浮虚拟摇杆已关闭")
        }
        syncJoystickSwitchUi()
    }

    private fun syncJoystickSwitchUi() {
        suppressJoySwitch = true
        swJoystick.isChecked = JoystickService.isRunning
        suppressJoySwitch = false
        btnJoystickFab.alpha = if (JoystickService.isRunning) 1f else 0.72f
    }

    private fun runPlaceSearch() {
        val q = etSearch.text.toString().trim()
        if (q.isEmpty()) {
            toast("请输入地名、地标名或经纬度")
            return
        }
        hideKeyboard()
        toast("正在搜索「$q」…")
        bgExec.execute {
            val hits = PlaceSearch.search(q)
            runOnUiThread {
                if (hits.isEmpty()) {
                    toast("未找到匹配地点，可尝试更具体的城市或地标名")
                    return@runOnUiThread
                }
                if (hits.size == 1) {
                    applySearchHit(hits.first())
                } else {
                    val labels = hits.map { "${it.name}\n${it.detail}" }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("选择目标地点")
                        .setItems(labels) { _, which -> applySearchHit(hits[which]) }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }
    }

    private fun applySearchHit(hit: PlaceSearch.PlaceResult) {
        etLat.setText(String.format(Locale.US, "%.6f", hit.lat))
        etLon.setText(String.format(Locale.US, "%.6f", hit.lon))
        cgCoordSys.check(R.id.chipWgs84)
        dropMarker(hit.lat, hit.lon, pan = true)
        map.controller.setZoom(16.0)
        refreshHeader()
        toast("已定位到：${hit.name}（点「应用位置」生效）")
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }

    private fun selectTab(idx: Int) {
        val tabs = listOf(tabLocation, tabRoute, tabReplay, tabAdvanced)
        val panels = listOf(panelLocation, panelRoute, panelReplay, panelAdvanced)
        tabs.forEachIndexed { i, tv ->
            val active = i == idx
            tv.setBackgroundResource(if (active) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
            tv.setTextColor(
                if (active) Color.WHITE else ContextCompat.getColor(this, R.color.text_secondary)
            )
            panels[i].visibility = if (active) View.VISIBLE else View.GONE
        }
    }

    private fun setMapMode(route: Boolean) {
        mapRouteMode = route
        btnMapModePin.setBackgroundResource(if (!route) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
        btnMapModePin.setTextColor(
            if (!route) Color.WHITE else ContextCompat.getColor(this, R.color.text_secondary)
        )
        btnMapModeRoute.setBackgroundResource(if (route) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
        btnMapModeRoute.setTextColor(
            if (route) Color.WHITE else ContextCompat.getColor(this, R.color.text_secondary)
        )
    }

    private fun setupMap() {
        map.setTileSource(amapStreet)
        map.setMultiTouchControls(true)
        @Suppress("DEPRECATION")
        map.setBuiltInZoomControls(false)
        map.controller.setZoom(14.0)

        map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                onMapTap(p.latitude, p.longitude)
                return true
            }

            override fun longPressHelper(p: GeoPoint): Boolean = false
        }))
    }

    private fun onMapTap(gcjLat: Double, gcjLon: Double) {
        val (wLat, wLon) = CoordTransform.gcj2wgs(gcjLat, gcjLon)
        if (mapRouteMode) {
            llTrackTuner.visibility = View.GONE
            routePoints.add(GpxCodec.Waypoint(wLat, wLon))
            redrawRouteOverlay()
            refreshRouteSummary()
        } else {
            etLat.setText(String.format(Locale.US, "%.6f", wLat))
            etLon.setText(String.format(Locale.US, "%.6f", wLon))
            cgCoordSys.check(R.id.chipWgs84)
            dropMarker(wLat, wLon, pan = true)
            refreshHeader()
        }
    }

    private fun dropMarker(wgsLat: Double, wgsLon: Double, pan: Boolean) {
        val (gLat, gLon) = CoordTransform.wgs2gcj(wgsLat, wgsLon)
        val point = GeoPoint(gLat, gLon)
        marker?.let { map.overlays.remove(it) }
        marker = Marker(map).apply {
            position = point
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            title = "目标位置"
        }
        map.overlays.add(marker)
        if (pan) map.controller.animateTo(point)
        map.invalidate()
    }

    // ---- 400m 操场一键生成与实时旋转微调 ----

    private fun generateTrackAtMapCenter() {
        val center = map.mapCenter
        val (wLat, wLon) = CoordTransform.gcj2wgs(center.latitude, center.longitude)
        trackCenter = wLat to wLon
        llTrackTuner.visibility = View.VISIBLE
        if (map.zoomLevelDouble < 16.5) {
            map.controller.setZoom(17.5)
        }
        regenerateCurrentTrack()
        toast("已在地图中心生成标准操场跑道（建议开右上角卫星图并拖动滑块对齐）")
    }

    private fun regenerateCurrentTrack() {
        val c = trackCenter ?: return
        val angle = sliderTrackAngle.value
        val len = sliderTrackLen.value
        val orientHint = when {
            angle < 15f || angle > 165f -> "南北向"
            angle in 75f..105f -> "东西向"
            else -> "斜向"
        }
        tvTrackAngle.text = String.format(Locale.US, "操场朝向: %.0f°（%s） · %.0fm", angle, orientHint, len)
        val track = TrackEngine.generateStandardTrack(
            centerLat = c.first,
            centerLon = c.second,
            rotationDeg = angle,
            perimeterMeters = len,
            counterClockwise = trackCcw,
        )
        routePoints.clear()
        routePoints.addAll(track)
        redrawRouteOverlay(showAllMarkers = false)
        refreshRouteSummary()
    }

    private fun redrawRouteOverlay(showAllMarkers: Boolean = true) {
        routeLine?.let { map.overlays.remove(it) }
        routeMarkers.forEach { map.overlays.remove(it) }
        routeMarkers.clear()

        if (routePoints.isEmpty()) {
            map.invalidate()
            return
        }

        val displayPts = if (chipSmooth.isChecked && routePoints.size >= 3 && llTrackTuner.visibility != View.VISIBLE) {
            TrackEngine.smoothCatmullRom(routePoints, closedLoop = false, subdivisionsPerSeg = 4)
        } else {
            routePoints
        }

        val gcjGeoPoints = displayPts.map { wp ->
            val (gLat, gLon) = CoordTransform.wgs2gcj(wp.lat, wp.lon)
            GeoPoint(gLat, gLon)
        }

        routeLine = Polyline(map).apply {
            setPoints(gcjGeoPoints)
            outlinePaint.color = ContextCompat.getColor(this@MainActivity, R.color.accent)
            outlinePaint.strokeWidth = 9f
        }
        map.overlays.add(routeLine)

        if (showAllMarkers && routePoints.size <= 20) {
            routePoints.forEachIndexed { idx, wp ->
                val (gLat, gLon) = CoordTransform.wgs2gcj(wp.lat, wp.lon)
                val m = Marker(map).apply {
                    position = GeoPoint(gLat, gLon)
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    title = if (idx == 0) "起点" else if (idx == routePoints.lastIndex) "终点" else "点 #${idx + 1}"
                }
                routeMarkers.add(m)
                map.overlays.add(m)
            }
        } else {
            val first = routePoints.first()
            val (gLat, gLon) = CoordTransform.wgs2gcj(first.lat, first.lon)
            val m = Marker(map).apply {
                position = GeoPoint(gLat, gLon)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = "起跑点"
            }
            routeMarkers.add(m)
            map.overlays.add(m)
        }
        map.invalidate()
    }

    private fun updatePaceReadout(speedMps: Float) {
        val pace = TrackEngine.formatPace(speedMps)
        val cad = TrackEngine.estimateCadence(speedMps)
        tvPaceReadout.text = String.format(Locale.US, "配速 %s · %.1f m/s · 预估步频 %d spm", pace, speedMps, cad)
    }

    private fun refreshRouteSummary() {
        if (routePoints.size < 2) {
            tvRouteSummary.text = "点「一键生成 400m 标准操场」，或在地图点击绘制任意路线。"
            return
        }
        val dist = TrackEngine.totalDistanceMeters(routePoints)
        val spd = sliderSpeed.value.coerceAtLeast(0.3f)
        val (mode, targetKm) = selectedGoalAndMode()
        val planM = if (targetKm > 0f) targetKm * 1000.0 else dist
        val eta = TrackEngine.formatDuration((planM / spd).toInt())
        val distText = if (dist >= 1000) String.format(Locale.US, "%.2f km", dist / 1000.0)
        else String.format(Locale.US, "%.0f m", dist)
        val goalLabel = if (targetKm > 0f) String.format(Locale.US, "目标 %.1f km（约 %.1f 圈）", targetKm, planM / dist.coerceAtLeast(1.0))
        else when (mode) {
            RouteService.MODE_ONCE -> "单次"
            RouteService.MODE_PINGPONG -> "往返"
            else -> "无限循环"
        }
        tvRouteSummary.text = "单圈/路线长 $distText · $goalLabel · 预计用时 $eta"
    }

    private fun selectedGoalAndMode(): Pair<Int, Float> = when (cgGoal.checkedChipId) {
        R.id.chipGoal15 -> RouteService.MODE_LOOP to 1.5f
        R.id.chipGoal20 -> RouteService.MODE_LOOP to 2.0f
        R.id.chipGoal30 -> RouteService.MODE_LOOP to 3.0f
        R.id.chipGoal50 -> RouteService.MODE_LOOP to 5.0f
        R.id.chipGoalOnce -> RouteService.MODE_ONCE to 0f
        R.id.chipGoalPingPong -> RouteService.MODE_PINGPONG to 0f
        else -> RouteService.MODE_LOOP to 0f
    }

    private fun handleRouteUpdate(intent: Intent) {
        val running = intent.getBooleanExtra(RouteService.EXTRA_RUNNING, false)
        val paused = intent.getBooleanExtra(RouteService.EXTRA_PAUSED, false)
        val finished = intent.getBooleanExtra(RouteService.EXTRA_FINISHED, false)
        val lat = intent.getDoubleExtra(RouteService.EXTRA_CUR_LAT, 0.0)
        val lon = intent.getDoubleExtra(RouteService.EXTRA_CUR_LON, 0.0)
        val speed = intent.getFloatExtra(RouteService.EXTRA_CUR_SPEED, 0f)
        val progress = intent.getIntExtra(RouteService.EXTRA_PROGRESS, 0)
        val distM = intent.getDoubleExtra(RouteService.EXTRA_DIST_M, 0.0)
        val targetM = intent.getDoubleExtra(RouteService.EXTRA_TARGET_M, 0.0)
        val elapsedSec = intent.getIntExtra(RouteService.EXTRA_ELAPSED_SEC, 0)
        val cadence = intent.getIntExtra(RouteService.EXTRA_CADENCE, 0)
        val replaying = lastActiveWasReplay

        if (lat != 0.0 || lon != 0.0) {
            etLat.setText(String.format(Locale.US, "%.6f", lat))
            etLon.setText(String.format(Locale.US, "%.6f", lon))
            dropMarker(lat, lon, pan = false)
        }

        if (running) {
            hudRunning.visibility = View.VISIBLE
            tvHudDist.text = if (targetM > 0.0) {
                String.format(Locale.US, "%.2f/%.1fkm", distM / 1000.0, targetM / 1000.0)
            } else {
                String.format(Locale.US, "%.2f km", distM / 1000.0)
            }
            tvHudPace.text = if (paused) "已暂停" else TrackEngine.formatPace(speed)
            tvHudCadence.text = "$cadence"
            tvHudTime.text = TrackEngine.formatDuration(elapsedSec)
            pbHudProgress.progress = progress
            val pauseText = if (paused) "继续" else "暂停"
            btnHudPause.text = pauseText
            btnRoutePause.text = pauseText
            btnReplayPause.text = pauseText
        } else {
            hudRunning.visibility = View.GONE
            btnRoutePause.text = "暂停"
            btnReplayPause.text = "暂停"
            if (finished) {
                toast(
                    String.format(
                        Locale.US,
                        "已完成目标里程 %.2f km · 用时 %s",
                        distM / 1000.0,
                        TrackEngine.formatDuration(elapsedSec),
                    )
                )
            }
            if (!replaying) refreshRouteSummary()
            refreshReplaySummary()
        }
        refreshHeader()
    }

    // ---- 真实轨迹录制 / 重演 ----

    private fun startTraceRecording() {
        if (TraceRecorder.isRunning) {
            toast("已在录制中")
            return
        }
        if (ReplayService.isRunning) {
            ReplayService.stop(this)
            toast("已停止重演，开始录制")
        }
        val need = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.ACCESS_FINE_LOCATION
            need += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.ACTIVITY_RECOGNITION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_REC)
            return
        }
        launchTraceRecorder()
    }

    private fun launchTraceRecorder() {
        val input = EditText(this).apply {
            hint = "轨迹名称（如 操场示范圈）"
            setText(TraceRecorder.defaultName())
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("开始录制真实轨迹")
            .setMessage("录制期间会自动关闭定位伪造，并记录真实 GPS、计步与气压数据。")
            .setView(input)
            .setPositiveButton("开始") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { TraceRecorder.defaultName() }
                TraceRecorder.start(this, name)
                tvRecStatus.text = "正在启动录制…"
                // 录制会把伪造总开关压成 0，界面同步显示为关
                suppressSwitch = true
                swEnable.isChecked = false
                suppressSwitch = false
                refreshHeader()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stopTraceRecording() {
        if (!TraceRecorder.isRunning) {
            toast("当前未在录制")
            return
        }
        TraceRecorder.stop(this)
    }

    private fun handleRecorderUpdate(intent: Intent) {
        val running = intent.getBooleanExtra(TraceRecorder.EXTRA_RUNNING, false)
        val finished = intent.getBooleanExtra(TraceRecorder.EXTRA_FINISHED, false)
        val msg = intent.getStringExtra(TraceRecorder.EXTRA_MESSAGE)
        if (running) {
            val samples = intent.getIntExtra(TraceRecorder.EXTRA_SAMPLES, 0)
            if (samples == 0) {
                tvRecStatus.text = msg ?: "录制中… 等待 GPS 定位"
            } else {
                val distM = intent.getDoubleExtra(TraceRecorder.EXTRA_DIST_M, 0.0)
                val elapsedSec = intent.getIntExtra(TraceRecorder.EXTRA_ELAPSED_SEC, 0)
                val steps = intent.getFloatExtra(TraceRecorder.EXTRA_STEPS, 0f)
                val alt = intent.getFloatExtra(TraceRecorder.EXTRA_ALT, 0f)
                val speed = intent.getFloatExtra(TraceRecorder.EXTRA_SPEED, 0f)
                val pressure = intent.getFloatExtra(TraceRecorder.EXTRA_PRESSURE, -1f)
                tvRecStatus.text = String.format(
                    Locale.US,
                    "录制中 · %s · %.2f km\n%d 步 · %d 点 · 海拔 %.1f m\n速度 %.1f m/s · 气压 %s",
                    TrackEngine.formatDuration(elapsedSec),
                    distM / 1000.0,
                    steps.toInt(),
                    samples,
                    alt,
                    speed,
                    if (pressure > 0f) String.format(Locale.US, "%.1f hPa", pressure) else "无",
                )
            }
        } else {
            if (msg != null) {
                tvRecStatus.text = msg
                toast(msg)
            }
            if (finished) {
                intent.getStringExtra(TraceRecorder.EXTRA_TRACE_ID)?.let { id ->
                    val trace = TraceStore.load(this, id)
                    if (trace != null) {
                        selectedTraceId = trace.id
                        selectedTraceName = trace.name
                    }
                }
            }
            // 录制期间伪造总开关被强制关闭，结束后按实际生效状态回填开关
            val eff = Prefs.readEffective(this)
            suppressSwitch = true
            swEnable.isChecked = eff.enabled
            suppressSwitch = false
            refreshReplaySummary()
        }
        refreshHeader()
    }

    private fun showTraceLibraryDialog() {
        val list = TraceStore.list(this)
        if (list.isEmpty()) {
            toast("轨迹库为空，先实地跑一圈并点「开始录制」")
            return
        }
        val labels = list.map { m ->
            String.format(
                Locale.US,
                "%s\n%.2f km · %s · %d 点 · %d 步%s",
                m.name,
                m.distanceM / 1000.0,
                TrackEngine.formatDuration((m.durationMs / 1000L).toInt()),
                m.sampleCount,
                m.stepCount.toInt(),
                if (m.hasPressure) " · 含气压" else "",
            )
        }.toMutableList()
        val exportRow = labels.size
        labels.add("导出当前选中轨迹的 GPX 到剪贴板")
        AlertDialog.Builder(this)
            .setTitle("轨迹库")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == exportRow) {
                    exportSelectedTraceGpx()
                    return@setItems
                }
                val m = list[which]
                selectedTraceId = m.id
                selectedTraceName = m.name
                refreshReplaySummary()
                previewTraceOnMap(m.id)
                toast("已选择「${m.name}」")
            }
            .setNeutralButton("导入 GPX") { _, _ -> importTraceFromClipboard() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun exportSelectedTraceGpx() {
        val id = selectedTraceId
        if (id == null) {
            toast("请先选择一条轨迹")
            return
        }
        val trace = TraceStore.load(this, id)
        if (trace == null) {
            toast("轨迹读取失败")
            return
        }
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("locationmask Trace", TraceStore.toGpx(trace)))
        toast("已复制 GPX（${trace.samples.size} 个采样点）到剪贴板")
    }

    private fun previewTraceOnMap(id: String) {
        val trace = TraceStore.load(this, id) ?: return
        val pts = trace.samples.map { GpxCodec.Waypoint(it.lat, it.lon) }
        if (pts.size < 2) return
        routePoints.clear()
        routePoints.addAll(pts)
        llTrackTuner.visibility = View.GONE
        redrawRouteOverlay(showAllMarkers = false)
        dropMarker(pts.first().lat, pts.first().lon, pan = true)
    }

    private fun importTraceFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString() ?: ""
        if (text.isBlank()) {
            toast("请先复制 GPX 文本到剪贴板")
            return
        }
        val trace = TraceStore.fromGpx(text, "导入轨迹 " + TraceRecorder.defaultName().removePrefix("示范轨迹 "))
        if (trace == null) {
            toast("剪贴板中未解析到有效 GPX 轨迹（至少 2 个点）")
            return
        }
        val saved = TraceStore.save(this, trace.name, trace.samples, trace.id)
        if (saved == null) {
            toast("保存导入轨迹失败")
            return
        }
        selectedTraceId = saved.id
        selectedTraceName = saved.name
        refreshReplaySummary()
        previewTraceOnMap(saved.id)
        toast("已导入「${saved.name}」（无计步与气压数据，重演时步频按速度合成）")
    }

    private fun promptRenameTrace() {
        val id = selectedTraceId
        if (id == null) {
            toast("请先在轨迹库中选择一条轨迹")
            return
        }
        val input = EditText(this).apply {
            hint = "新的轨迹名称"
            setText(selectedTraceName)
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名轨迹")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    toast("名称不能为空")
                    return@setPositiveButton
                }
                if (TraceStore.rename(this, id, name)) {
                    selectedTraceName = name
                    refreshReplaySummary()
                    toast("已重命名为「$name」")
                } else {
                    toast("重命名失败")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptDeleteTrace() {
        val id = selectedTraceId
        if (id == null) {
            toast("请先在轨迹库中选择一条轨迹")
            return
        }
        if (ReplayService.isRunning) {
            toast("正在重演该轨迹，请先停止")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除轨迹")
            .setMessage("确定删除「$selectedTraceName」？删除后不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                if (TraceStore.delete(this, id)) {
                    selectedTraceId = null
                    selectedTraceName = ""
                    refreshReplaySummary()
                    toast("已删除")
                } else {
                    toast("删除失败")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun selectedReplayMode(): Int = when (cgReplayMode.checkedChipId) {
        R.id.chipReplayOnce -> ReplayService.MODE_ONCE
        R.id.chipReplayPingPong -> ReplayService.MODE_PINGPONG
        else -> ReplayService.MODE_LOOP
    }

    private fun selectedReplayScale(): Float = when (cgReplaySpeed.checkedChipId) {
        R.id.chipRs125 -> 1.25f
        R.id.chipRs15 -> 1.5f
        R.id.chipRs20 -> 2.0f
        else -> 1.0f
    }

    private fun selectedReplayGoalKm(): Float = when (cgReplayGoal.checkedChipId) {
        R.id.chipRGoal15 -> 1.5f
        R.id.chipRGoal20 -> 2.0f
        R.id.chipRGoal30 -> 3.0f
        else -> 0f
    }

    private fun refreshReplaySummary() {
        val id = selectedTraceId
        if (id == null) {
            tvReplaySummary.text = "当前轨迹：未选择（点「轨迹库」挑选）"
            return
        }
        val trace = TraceStore.load(this, id)
        if (trace == null) {
            selectedTraceId = null
            selectedTraceName = ""
            tvReplaySummary.text = "当前轨迹：未选择（点「轨迹库」挑选）"
            return
        }
        val modeLabel = when (selectedReplayMode()) {
            ReplayService.MODE_ONCE -> "单次"
            ReplayService.MODE_PINGPONG -> "往返"
            else -> "循环"
        }
        val scale = selectedReplayScale()
        val goalKm = selectedReplayGoalKm()
        val goalLabel = if (goalKm > 0f) String.format(Locale.US, "目标 %.1f km", goalKm) else "不限里程"
        tvReplaySummary.text = String.format(
            Locale.US,
            "当前轨迹：%s\n%.2f km · 用时 %s · %d 点\n%d 步 · 平均步频 %d spm · %s\n模式 %s · 倍速 %.2f× · %s",
            trace.name,
            trace.distanceM / 1000.0,
            TrackEngine.formatDuration((trace.durationMs / 1000L).toInt()),
            trace.samples.size,
            trace.stepCount.toInt(),
            trace.avgCadence,
            if (trace.hasPressure) "含气压" else "无气压（按海拔换算）",
            modeLabel,
            scale,
            goalLabel,
        )
    }

    private fun startTraceReplay() {
        val id = selectedTraceId
        if (id == null) {
            toast("请先在轨迹库中选择一条轨迹")
            return
        }
        if (TraceRecorder.isRunning) {
            toast("正在录制中，请先停止录制")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        lastActiveWasReplay = true
        suppressSwitch = true
        swEnable.isChecked = true
        suppressSwitch = false
        ReplayService.start(
            ctx = this,
            traceId = id,
            mode = selectedReplayMode(),
            scale = selectedReplayScale(),
            targetKm = selectedReplayGoalKm(),
        )
        refreshHeader()
        toast("重演已启动：按录制数据原样回放")
    }

    private fun stopTraceReplay() {
        if (!ReplayService.isRunning) {
            toast("当前未在重演")
            return
        }
        ReplayService.stop(this)
        hudRunning.visibility = View.GONE
        btnReplayPause.text = "暂停"
        refreshHeader()
        toast("已停止重演")
    }

    // ---- 路线启动 / 停止 / 路线库 ----

    private fun startRoutePlayback() {
        if (routePoints.size < 2) {
            toast("请先点击「一键生成 400m 标准操场」，或在地图点选至少 2 个航点")
            return
        }
        if (ReplayService.isRunning) ReplayService.stop(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        val speed = sliderSpeed.value
        val acc = etAcc.text.toString().toFloatOrNull()?.coerceIn(1f, 50f) ?: 5f
        val alt = etAlt.text.toString().toFloatOrNull() ?: 45f
        val (mode, targetKm) = selectedGoalAndMode()
        val smooth = chipSmooth.isChecked
        val realistic = chipRealistic.isChecked

        // 自动联动开启步频传感器同步
        if (chipAutoStep.isChecked && !swStepSync.isChecked) {
            swStepSync.isChecked = true
            bgExec.execute { Prefs.syncStepSync(true) }
        }

        suppressSwitch = true
        swEnable.isChecked = true
        suppressSwitch = false

        lastActiveWasReplay = false
        RouteService.start(
            ctx = this,
            points = routePoints.toList(),
            speedMps = speed,
            acc = acc,
            alt = alt,
            mode = mode,
            targetKm = targetKm,
            smooth = smooth,
            realisticPace = realistic,
        )
        refreshHeader()
        toast("路线模拟已启动")
    }

    private fun stopRoutePlayback() {
        RouteService.stop(this)
        hudRunning.visibility = View.GONE
        btnRoutePause.text = "暂停"
        refreshHeader()
        refreshRouteSummary()
        toast("已停止模拟")
    }

    private fun promptSaveRoute() {
        if (routePoints.size < 2) {
            toast("当前没有可保存的路线（至少需要 2 个航点）")
            return
        }
        val input = EditText(this).apply {
            hint = "路线名称（如 北区 400m 操场）"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("保存到路线库")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "路线 ${routePoints.size}点" }
                saveRouteToPrefs(name, routePoints)
                toast("已保存路线「$name」")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveRouteToPrefs(name: String, pts: List<GpxCodec.Waypoint>) {
        val arr = loadSavedRoutesJson()
        val newArr = JSONArray()
        val item = JSONObject().apply {
            put("name", name)
            val pArr = JSONArray()
            for (p in pts) {
                pArr.put(JSONArray().put(p.lat).put(p.lon))
            }
            put("pts", pArr)
        }
        newArr.put(item)
        for (i in 0 until arr.length()) {
            val old = arr.optJSONObject(i) ?: continue
            if (old.optString("name") != name && newArr.length() < 15) {
                newArr.put(old)
            }
        }
        Prefs.write(this).edit().putString(Prefs.K_SAVED_ROUTES, newArr.toString()).apply()
    }

    private fun loadSavedRoutesJson(): JSONArray {
        val raw = Prefs.write(this).getString(Prefs.K_SAVED_ROUTES, null) ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
    }

    private fun showRouteLibraryDialog() {
        val arr = loadSavedRoutesJson()
        if (arr.length() == 0) {
            toast("路线库为空，生成操场或画好路线后点「保存当前路线」")
            return
        }
        val names = Array(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            val cnt = obj.optJSONArray("pts")?.length() ?: 0
            "${obj.optString("name")}（${cnt} 点）"
        }
        AlertDialog.Builder(this)
            .setTitle("我的路线库")
            .setItems(names) { _, which ->
                val obj = arr.getJSONObject(which)
                val pArr = obj.optJSONArray("pts") ?: return@setItems
                val loaded = mutableListOf<GpxCodec.Waypoint>()
                for (j in 0 until pArr.length()) {
                    val pair = pArr.optJSONArray(j) ?: continue
                    loaded.add(GpxCodec.Waypoint(pair.getDouble(0), pair.getDouble(1)))
                }
                if (loaded.size >= 2) {
                    routePoints.clear()
                    routePoints.addAll(loaded)
                    llTrackTuner.visibility = View.GONE
                    redrawRouteOverlay(showAllMarkers = loaded.size <= 20)
                    refreshRouteSummary()
                    dropMarker(loaded.first().lat, loaded.first().lon, pan = true)
                    toast("已加载「${obj.optString("name")}」")
                }
            }
            .setNeutralButton("清空库") { _, _ ->
                Prefs.write(this).edit().remove(Prefs.K_SAVED_ROUTES).apply()
                toast("已清空路线库")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun importGpxFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString() ?: ""
        if (text.isBlank()) {
            toast("请先复制 GPX 文本或坐标列表到剪贴板")
            return
        }
        val pts = GpxCodec.parse(text)
        if (pts.size < 2) {
            toast("剪贴板中未解析到有效路线（至少 2 个航点）")
            return
        }
        routePoints.clear()
        routePoints.addAll(pts)
        llTrackTuner.visibility = View.GONE
        redrawRouteOverlay(showAllMarkers = pts.size <= 20)
        refreshRouteSummary()
        dropMarker(pts.first().lat, pts.first().lon, pan = true)
        toast("已导入 ${pts.size} 个航点")
    }

    private fun exportGpxToClipboard() {
        if (routePoints.size < 2) {
            toast("当前路线不足 2 个航点")
            return
        }
        val gpx = GpxCodec.export(routePoints)
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("locationmask GPX", gpx))
        toast("已复制 GPX（${routePoints.size} 个航点）到剪贴板")
    }

    // ---- 单点定位读写与验证 ----

    private fun loadInitialState() {
        val eff = Prefs.readEffective(this)
        val p = Prefs.write(this)

        val lat = eff.lat
            ?: p.getString(Prefs.K_LAT, null)?.toDoubleOrNull()
            ?: p.getFloat(Prefs.K_LAT_LEGACY, 39.908722f).toDouble()
        val lon = eff.lon
            ?: p.getString(Prefs.K_LON, null)?.toDoubleOrNull()
            ?: p.getFloat(Prefs.K_LON_LEGACY, 116.397499f).toDouble()

        etLat.setText(String.format(Locale.US, "%.6f", lat))
        etLon.setText(String.format(Locale.US, "%.6f", lon))
        etAcc.setText(String.format(Locale.US, "%.1f", eff.acc))
        etSpeed.setText(String.format(Locale.US, "%.1f", eff.speed))
        etAlt.setText(String.format(Locale.US, "%.1f", eff.alt))

        suppressSwitch = true
        swEnable.isChecked = eff.enabled
        suppressSwitch = false

        swJitter.isChecked = eff.jitter
        swStepSync.isChecked = eff.stepSync
        swHideSelf.isChecked = eff.hideSelf
        etCompatPkgs.setText(eff.compatPkgs)
        rgWifiMode.check(
            when (eff.wifiMode) {
                Prefs.WIFI_MODE_SYNTHETIC -> R.id.rbWifiSynthetic
                Prefs.WIFI_MODE_COMPAT -> R.id.rbWifiCompat
                else -> R.id.rbWifiBlock
            }
        )

        dropMarker(lat, lon, pan = true)
        refreshHeader()
    }

    private fun refreshHeader() {
        val runningRoute = RouteService.isRunning
        val runningReplay = ReplayService.isRunning
        val recording = TraceRecorder.isRunning
        val paused = RouteService.isPaused || ReplayService.isPaused
        val on = swEnable.isChecked || runningRoute || runningReplay
        tvState.text = when {
            recording -> "录制真实轨迹中"
            paused -> getString(R.string.state_paused)
            runningReplay -> "轨迹重演中"
            runningRoute -> getString(R.string.state_route)
            on -> getString(R.string.state_on)
            else -> getString(R.string.state_off)
        }
        tvState.setBackgroundResource(if (on || recording) R.drawable.bg_pill_on else R.drawable.bg_pill_off)
        tvState.setTextColor(
            ContextCompat.getColor(this, if (on || recording) R.color.success else R.color.pill_off_text)
        )
        tvCoordSummary.text = "${etLat.text}, ${etLon.text}"
    }

    private fun selectedCoordSys(): CoordTransform.CoordSys = when (cgCoordSys.checkedChipId) {
        R.id.chipGcj02 -> CoordTransform.CoordSys.GCJ02
        R.id.chipBd09 -> CoordTransform.CoordSys.BD09
        else -> CoordTransform.CoordSys.WGS84
    }

    private fun saveLocation(showToast: Boolean) {
        val latRaw = etLat.text.toString().toDoubleOrNull()
        val lonRaw = etLon.text.toString().toDoubleOrNull()
        if (latRaw == null || lonRaw == null) {
            if (showToast) toast("经纬度格式不正确")
            return
        }
        val (lat, lon) = CoordTransform.toWgs84(latRaw, lonRaw, selectedCoordSys())
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            toast("坐标超出有效范围")
            return
        }

        val acc = etAcc.text.toString().toFloatOrNull()?.coerceIn(1f, 500f) ?: 5f
        val speed = etSpeed.text.toString().toFloatOrNull()?.coerceAtLeast(0f) ?: 0f
        val alt = etAlt.text.toString().toFloatOrNull() ?: 45f

        // 点「应用位置」时若总开关尚未打开，自动帮用户打开，省去多点一次的麻烦
        if (showToast && !swEnable.isChecked) {
            suppressSwitch = true
            swEnable.isChecked = true
            suppressSwitch = false
        }
        val enabled = swEnable.isChecked

        if (selectedCoordSys() != CoordTransform.CoordSys.WGS84) {
            etLat.setText(String.format(Locale.US, "%.6f", lat))
            etLon.setText(String.format(Locale.US, "%.6f", lon))
            cgCoordSys.check(R.id.chipWgs84)
        }

        val cfg = Config(lat = lat, lon = lon, acc = acc, speed = speed, bearing = 0f, alt = alt)
        Prefs.write(this).edit()
            .putBoolean(Prefs.K_ENABLED, enabled)
            .putString(Prefs.K_LAT, String.format(Locale.US, "%.6f", lat))
            .putString(Prefs.K_LON, String.format(Locale.US, "%.6f", lon))
            .putFloat(Prefs.K_ACC, acc)
            .putFloat(Prefs.K_SPEED, speed)
            .putFloat(Prefs.K_ALT, alt)
            .apply()

        dropMarker(lat, lon, pan = true)
        refreshHeader()

        bgExec.execute {
            val r = Prefs.syncLocationAndFlag(cfg, enabled)
            runOnUiThread {
                if (showToast) {
                    toast(
                        if (r.isSuccess) "已即时生效（无需重启）"
                        else "写入失败（请检查 Root 授权）：${r.exceptionOrNull()?.message}"
                    )
                }
            }
        }
    }

    private fun restoreReal() {
        if (RouteService.isRunning) RouteService.stop(this)
        if (ReplayService.isRunning) ReplayService.stop(this)
        if (TraceRecorder.isRunning) TraceRecorder.stop(this)
        if (JoystickService.isRunning) JoystickService.stop(this)
        syncJoystickSwitchUi()

        suppressSwitch = true
        swEnable.isChecked = false
        suppressSwitch = false
        refreshHeader()

        val lat = etLat.text.toString().toDoubleOrNull() ?: 39.908722
        val lon = etLon.text.toString().toDoubleOrNull() ?: 116.397499
        val acc = etAcc.text.toString().toFloatOrNull() ?: 5f
        val alt = etAlt.text.toString().toFloatOrNull() ?: 45f
        val cfg = Config(lat, lon, acc, 0f, 0f, alt)

        bgExec.execute {
            val r = Prefs.syncLocationAndFlag(cfg, enabled = false)
            runOnUiThread {
                if (r.isSuccess) {
                    toast("已恢复真实定位，正在验证回包…")
                    tvFix.postDelayed({ verifyLocation() }, 950)
                } else {
                    toast("关闭失败：${r.exceptionOrNull()?.message}")
                }
            }
        }
    }

    private fun verifyLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
                REQ_LOC,
            )
            toast("请先授予定位权限后再点验证")
            return
        }

        val eff = Prefs.readEffective(this)
        val target = if (eff.lat != null && eff.lon != null) eff.lat to eff.lon else null
        val spoofing = eff.enabled

        tvFix.visibility = View.VISIBLE
        tvFix.text = "正在向系统请求定位…"
        val lm = getSystemService(LocationManager::class.java)
            ?: run { tvFix.text = "无法获取 LocationManager"; return }

        fun describe(src: String, l: Location): String {
            val distM = target?.let {
                CoordTransform.distanceMeters(l.latitude, l.longitude, it.first, it.second)
            }
            val verdict = when {
                !spoofing -> "真实定位（伪造已关闭）"
                distM != null && distM < 15.0 ->
                    String.format(Locale.US, "✓ 已命中目标（偏差 %.1fm）", distM)
                else -> "✗ 未命中目标（请检查 LSPosed 作用域是否勾选本 App）"
            }
            @Suppress("DEPRECATION")
            val isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) l.isMock else l.isFromMockProvider
            val sats = l.extras?.getInt("satellites", -1) ?: -1
            val satInfo = if (sats > 0) "  卫星=$sats" else ""
            return String.format(
                Locale.US,
                "回包[%s] %.6f, %.6f\nprovider=%s  精度=%.1fm  mock=%s%s\n%s",
                src, l.latitude, l.longitude, l.provider, l.accuracy,
                if (isMock) "是" else "否", satInfo, verdict,
            )
        }

        runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }
            .getOrNull()?.let { tvFix.text = describe("缓存-gps", it) }
            ?: runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }
                .getOrNull()?.let { tvFix.text = describe("缓存-network", it) }

        val gotFresh = AtomicBoolean(false)
        val providers = lm.getProviders(true)
        if (providers.isEmpty()) {
            tvFix.text = "${tvFix.text}\n无可用定位 Provider"
            return
        }

        lateinit var listener: LocationListener
        val stop = { runCatching { lm.removeUpdates(listener) } }
        listener = LocationListener { l ->
            gotFresh.set(true)
            tvFix.text = describe("实时", l)
            stop()
        }

        providers.forEach { p ->
            runCatching { lm.requestLocationUpdates(p, 1000L, 0f, listener, Looper.getMainLooper()) }
        }
        tvFix.postDelayed({
            stop()
            if (!gotFresh.get()) {
                tvFix.text = "${tvFix.text}\n（8s 内未等到新回调，上方为缓存值）"
            }
        }, 8000)
    }

    // ---- 高级策略与诊断 ----

    private fun saveAdvancedSettings() {
        val wifiMode = when (rgWifiMode.checkedRadioButtonId) {
            R.id.rbWifiSynthetic -> Prefs.WIFI_MODE_SYNTHETIC
            R.id.rbWifiCompat -> Prefs.WIFI_MODE_COMPAT
            else -> Prefs.WIFI_MODE_BLOCK
        }
        val compatPkgs = etCompatPkgs.text.toString()
        val jitter = swJitter.isChecked
        val stepSync = swStepSync.isChecked
        val hideSelf = swHideSelf.isChecked

        bgExec.execute {
            val r = Prefs.syncAdvanced(wifiMode, compatPkgs, jitter, stepSync, hideSelf)
            runOnUiThread {
                toast(
                    if (r.isSuccess) "防线策略已保存（即时生效）"
                    else "保存失败：${r.exceptionOrNull()?.message}"
                )
                refreshDiagnosticsAsync()
            }
        }
    }

    private fun refreshDiagnosticsAsync() {
        tvStatus.text = "正在检测环境…"
        bgExec.execute {
            val (hasRoot, hasLspd) = Prefs.probeEnvironment()
            val eff = Prefs.readEffective(this)
            val wifiLabel = when (eff.wifiMode) {
                Prefs.WIFI_MODE_SYNTHETIC -> "虚拟 AP 伪装"
                Prefs.WIFI_MODE_COMPAT -> "全局兼容放行"
                else -> "严格屏蔽"
            }
            val report = buildString {
                appendLine("版本      : locationmask v0.5.0 (API 28+ · 纯 App 架构)")
                appendLine("Root 授权 : ${if (hasRoot) "✓ 可用" else "✗ 未授权或不可用"}")
                appendLine("Xposed框架: ${if (hasLspd) "✓ 已检测到 LSPosed / Vector" else "未在 /data/adb 检测到（第三方移植环境内置框架可忽略）"}")
                appendLine("生效状态  : ${if (eff.enabled) "开" else "关"}  |  WiFi策略: $wifiLabel")
                appendLine("当前坐标  : ${if (eff.lat != null && eff.lon != null) String.format(Locale.US, "%.6f, %.6f", eff.lat, eff.lon) else "未写入"}")
                appendLine("兼容白名单: ${eff.compatPkgs.ifBlank { "（空）" }}")
                appendLine("拟真/步频 : 漂移=${if (eff.jitter) "开" else "关"}  步频=${if (eff.stepSync) "开" else "关"}  自隐藏=${if (eff.hideSelf) "开" else "关"}")
                appendLine("轨迹库    : ${TraceStore.list(this@MainActivity).size} 条")
                append("作用域提醒: 仅勾选目标 App + com.air.locspoof，切勿勾选系统框架")
            }
            runOnUiThread { tvStatus.text = report }
        }
    }

    // ---- 收藏与离线快捷城市 ----

    private data class City(val name: String, val lat: Double, val lon: Double)

    private val CITIES = listOf(
        City("北京", 39.908722, 116.397499),
        City("上海", 31.230416, 121.473701),
        City("广州", 23.129110, 113.264385),
        City("深圳", 22.543096, 114.057865),
        City("杭州", 30.274085, 120.155070),
        City("成都", 30.572816, 104.066801),
        City("武汉", 30.592849, 114.305539),
        City("西安", 34.341574, 108.939770),
        City("南京", 32.060255, 118.796877),
        City("重庆", 29.557210, 106.577130),
    )

    private fun populateCities() {
        llCities.removeAllViews()
        for (c in CITIES) {
            llCities.addView(makeChip(c.name) {
                etLat.setText(String.format(Locale.US, "%.6f", c.lat))
                etLon.setText(String.format(Locale.US, "%.6f", c.lon))
                cgCoordSys.check(R.id.chipWgs84)
                saveLocation(showToast = true)
            })
        }
    }

    private fun promptAddFav() {
        val latRaw = etLat.text.toString().toDoubleOrNull()
        val lonRaw = etLon.text.toString().toDoubleOrNull()
        if (latRaw == null || lonRaw == null) {
            toast("请先填写有效坐标")
            return
        }
        val (lat, lon) = CoordTransform.toWgs84(latRaw, lonRaw, selectedCoordSys())
        val input = EditText(this).apply {
            hint = "地点名称（如 图书馆、操场）"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("收藏当前地点")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val label = input.text.toString().trim()
                    .replace("|", "").replace(";", "")
                    .ifEmpty { String.format(Locale.US, "%.3f,%.3f", lat, lon) }
                addFav(label, lat, lon)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun addFav(label: String, lat: Double, lon: Double) {
        val p = Prefs.write(this)
        val list = loadFavEntries().toMutableList()
        val entry = "$label|${String.format(Locale.US, "%.6f", lat)}|${String.format(Locale.US, "%.6f", lon)}"
        list.removeAll { it.startsWith("$label|") }
        list.add(0, entry)
        while (list.size > 12) list.removeAt(list.lastIndex)
        p.edit().putString(Prefs.K_FAVS, list.joinToString(";")).apply()
        renderFavs()
        toast("已收藏「$label」")
    }

    private fun loadFavEntries(): List<String> {
        val p = Prefs.write(this)
        val v2 = p.getString(Prefs.K_FAVS, null)
        if (!v2.isNullOrBlank()) return v2.split(";").filter { it.isNotBlank() }
        val legacy = p.getString(Prefs.K_FAVS_LEGACY, "") ?: ""
        return legacy.split(";").filter { it.contains(",") }.mapNotNull { item ->
            val parts = item.split(",")
            val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
            "${String.format(Locale.US, "%.3f,%.3f", lat, lon)}|$lat|$lon"
        }
    }

    private fun renderFavs() {
        llFavs.removeAllViews()
        val list = loadFavEntries()
        tvFavHeader.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        if (list.isEmpty()) return

        for (item in list) {
            val parts = item.split("|")
            if (parts.size != 3) continue
            val label = parts[0]
            val lat = parts[1].toDoubleOrNull() ?: continue
            val lon = parts[2].toDoubleOrNull() ?: continue

            val chip = makeChip(label) {
                etLat.setText(String.format(Locale.US, "%.6f", lat))
                etLon.setText(String.format(Locale.US, "%.6f", lon))
                cgCoordSys.check(R.id.chipWgs84)
                saveLocation(showToast = true)
            }
            chip.setOnLongClickListener {
                val cur = loadFavEntries().filter { it != item }
                Prefs.write(this).edit().putString(Prefs.K_FAVS, cur.joinToString(";")).apply()
                renderFavs()
                toast("已移除收藏「$label」")
                true
            }
            llFavs.addView(chip)
        }
    }

    private fun makeChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 11.5f
        gravity = Gravity.CENTER
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
        setBackgroundResource(R.drawable.bg_chip)
        setPadding(26, 11, 26, 11)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = 10 }
        setOnClickListener { onClick() }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString() ?: ""
        if (text.isBlank()) {
            toast("剪贴板是空的")
            return
        }
        val nums = Regex("""-?\d{1,3}\.\d{3,}""").findAll(text)
            .mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (nums.size < 2) {
            toast("剪贴板里没找到一对经纬度")
            return
        }
        val (lat, lon) = if (nums[0] > 90.0 && nums[1] in -90.0..90.0) {
            nums[1] to nums[0]
        } else {
            nums[0] to nums[1]
        }
        etLat.setText(String.format(Locale.US, "%.6f", lat))
        etLon.setText(String.format(Locale.US, "%.6f", lon))
        cgCoordSys.check(R.id.chipGcj02)
        refreshHeader()
        toast("已粘贴（默认选 GCJ-02；百度坐标选 BD-09，标准坐标选 WGS-84）")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        super.onPause()
        map.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        bgExec.shutdownNow()
        map.onDetach()
    }
}
