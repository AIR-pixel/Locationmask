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
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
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
    private lateinit var swEnable: SwitchCompat
    private lateinit var tvState: TextView
    private lateinit var tvCoordSummary: TextView

    // 浮层模式与标签
    private lateinit var btnMapModePin: TextView
    private lateinit var btnMapModeRoute: TextView
    private lateinit var tabLocation: TextView
    private lateinit var tabRoute: TextView
    private lateinit var tabAdvanced: TextView
    private lateinit var panelLocation: View
    private lateinit var panelRoute: View
    private lateinit var panelAdvanced: View

    // Tab 1: 单点定位
    private lateinit var etLat: EditText
    private lateinit var etLon: EditText
    private lateinit var etAcc: EditText
    private lateinit var etSpeed: EditText
    private lateinit var etAlt: EditText
    private lateinit var rgCoordSys: RadioGroup
    private lateinit var tvFix: TextView
    private lateinit var tvFavHeader: TextView
    private lateinit var llFavs: LinearLayout
    private lateinit var llCities: LinearLayout

    // Tab 2: 路线模拟
    private lateinit var tvRouteSummary: TextView
    private lateinit var etRouteSpeed: EditText
    private lateinit var rgRouteMode: RadioGroup

    // Tab 3: 高级与诊断
    private lateinit var swJitter: SwitchCompat
    private lateinit var swStepSync: SwitchCompat
    private lateinit var swHideSelf: SwitchCompat
    private lateinit var rgWifiMode: RadioGroup
    private lateinit var etCompatPkgs: EditText
    private lateinit var tvStatus: TextView

    private var marker: Marker? = null
    private var routeLine: Polyline? = null
    private val routeMarkers = mutableListOf<Marker>()
    private val routePoints = mutableListOf<GpxCodec.Waypoint>()

    private var mapRouteMode = false
    private var suppressSwitch = false

    private val bgExec = Executors.newSingleThreadExecutor()
    private val REQ_LOC = 1001
    private val REQ_NOTIF = 1002

    private val routeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != RouteService.ACTION_UPDATE) return
            val running = intent.getBooleanExtra(RouteService.EXTRA_RUNNING, false)
            val lat = intent.getDoubleExtra(RouteService.EXTRA_CUR_LAT, 0.0)
            val lon = intent.getDoubleExtra(RouteService.EXTRA_CUR_LON, 0.0)
            val bearing = intent.getFloatExtra(RouteService.EXTRA_CUR_BEARING, 0f)
            val speed = intent.getFloatExtra(RouteService.EXTRA_CUR_SPEED, 0f)
            val progress = intent.getIntExtra(RouteService.EXTRA_PROGRESS, 0)
            if (running && (lat != 0.0 || lon != 0.0)) {
                etLat.setText(String.format(Locale.US, "%.6f", lat))
                etLon.setText(String.format(Locale.US, "%.6f", lon))
                dropMarker(lat, lon, pan = false)
                tvRouteSummary.text = String.format(
                    Locale.US,
                    "运行中 · 进度 %d%% · %.2f m/s · 方位 %.0f°\n当前坐标: %.6f, %.6f",
                    progress, speed, bearing, lat, lon,
                )
            } else {
                refreshRouteSummary()
            }
            refreshHeader()
        }
    }

    private val amapSource = object : OnlineTileSourceBase(
        "AMap", 3, 18, 256, "",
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
        refreshDiagnosticsAsync()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(RouteService.ACTION_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(routeReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(routeReceiver, filter)
        }
        refreshHeader()
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(routeReceiver) }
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
    }

    private fun bindViews() {
        map = findViewById(R.id.map)
        swEnable = findViewById(R.id.swEnable)
        tvState = findViewById(R.id.tvState)
        tvCoordSummary = findViewById(R.id.tvCoordSummary)

        btnMapModePin = findViewById(R.id.btnMapModePin)
        btnMapModeRoute = findViewById(R.id.btnMapModeRoute)
        tabLocation = findViewById(R.id.tabLocation)
        tabRoute = findViewById(R.id.tabRoute)
        tabAdvanced = findViewById(R.id.tabAdvanced)
        panelLocation = findViewById(R.id.panelLocation)
        panelRoute = findViewById(R.id.panelRoute)
        panelAdvanced = findViewById(R.id.panelAdvanced)

        etLat = findViewById(R.id.etLat)
        etLon = findViewById(R.id.etLon)
        etAcc = findViewById(R.id.etAcc)
        etSpeed = findViewById(R.id.etSpeed)
        etAlt = findViewById(R.id.etAlt)
        rgCoordSys = findViewById(R.id.rgCoordSys)
        tvFix = findViewById(R.id.tvFix)
        tvFavHeader = findViewById(R.id.tvFavHeader)
        llFavs = findViewById(R.id.llFavs)
        llCities = findViewById(R.id.llCities)

        tvRouteSummary = findViewById(R.id.tvRouteSummary)
        etRouteSpeed = findViewById(R.id.etRouteSpeed)
        rgRouteMode = findViewById(R.id.rgRouteMode)

        swJitter = findViewById(R.id.swJitter)
        swStepSync = findViewById(R.id.swStepSync)
        swHideSelf = findViewById(R.id.swHideSelf)
        rgWifiMode = findViewById(R.id.rgWifiMode)
        etCompatPkgs = findViewById(R.id.etCompatPkgs)
        tvStatus = findViewById(R.id.tvStatus)

        // 地图模式
        btnMapModePin.setOnClickListener { setMapMode(route = false) }
        btnMapModeRoute.setOnClickListener { setMapMode(route = true) }

        // 三标签切换
        tabLocation.setOnClickListener { selectTab(0) }
        tabRoute.setOnClickListener {
            selectTab(1)
            setMapMode(route = true)
        }
        tabAdvanced.setOnClickListener {
            selectTab(2)
            refreshDiagnosticsAsync()
        }

        // 单点操作
        findViewById<View>(R.id.btnSave).setOnClickListener { saveLocation(showToast = true) }
        findViewById<View>(R.id.btnVerify).setOnClickListener { verifyLocation() }
        findViewById<View>(R.id.btnRestore).setOnClickListener { restoreReal() }
        findViewById<View>(R.id.btnPaste).setOnClickListener { pasteFromClipboard() }
        findViewById<View>(R.id.btnFav).setOnClickListener { promptAddFav() }

        swEnable.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (!checked && RouteService.isRunning) {
                RouteService.stop(this)
            }
            saveLocation(showToast = false)
            refreshHeader()
        }

        // 路线操作
        findViewById<View>(R.id.btnSpdWalk).setOnClickListener { etRouteSpeed.setText("1.4") }
        findViewById<View>(R.id.btnSpdJog).setOnClickListener { etRouteSpeed.setText("2.8") }
        findViewById<View>(R.id.btnSpdBike).setOnClickListener { etRouteSpeed.setText("5.5") }
        findViewById<View>(R.id.btnSpdCar).setOnClickListener { etRouteSpeed.setText("12.0") }
        findViewById<View>(R.id.btnRouteStart).setOnClickListener { startRoutePlayback() }
        findViewById<View>(R.id.btnRouteStop).setOnClickListener { stopRoutePlayback() }
        findViewById<View>(R.id.btnRouteUndo).setOnClickListener {
            if (routePoints.isNotEmpty()) {
                routePoints.removeAt(routePoints.lastIndex)
                redrawRouteOverlay()
                refreshRouteSummary()
            }
        }
        findViewById<View>(R.id.btnRouteClear).setOnClickListener {
            routePoints.clear()
            redrawRouteOverlay()
            refreshRouteSummary()
        }
        findViewById<View>(R.id.btnGpxImport).setOnClickListener { importGpxFromClipboard() }
        findViewById<View>(R.id.btnGpxExport).setOnClickListener { exportGpxToClipboard() }

        // 高级策略
        findViewById<View>(R.id.btnPresetWechat).setOnClickListener { appendCompatPkg("com.tencent.mm") }
        findViewById<View>(R.id.btnPresetQq).setOnClickListener { appendCompatPkg("com.tencent.mobileqq") }
        findViewById<View>(R.id.btnSaveAdvanced).setOnClickListener { saveAdvancedSettings() }
    }

    private fun selectTab(idx: Int) {
        val tabs = listOf(tabLocation, tabRoute, tabAdvanced)
        val panels = listOf(panelLocation, panelRoute, panelAdvanced)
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
        map.setTileSource(amapSource)
        map.setMultiTouchControls(true)
        map.setBuiltInZoomControls(false)
        map.controller.setZoom(12.0)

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
            routePoints.add(GpxCodec.Waypoint(wLat, wLon))
            redrawRouteOverlay()
            refreshRouteSummary()
        } else {
            etLat.setText(String.format(Locale.US, "%.6f", wLat))
            etLon.setText(String.format(Locale.US, "%.6f", wLon))
            rgCoordSys.check(R.id.rbWgs84)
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

    private fun redrawRouteOverlay() {
        routeLine?.let { map.overlays.remove(it) }
        routeMarkers.forEach { map.overlays.remove(it) }
        routeMarkers.clear()

        if (routePoints.isEmpty()) {
            map.invalidate()
            return
        }

        val gcjGeoPoints = routePoints.map { wp ->
            val (gLat, gLon) = CoordTransform.wgs2gcj(wp.lat, wp.lon)
            GeoPoint(gLat, gLon)
        }

        routeLine = Polyline(map).apply {
            setPoints(gcjGeoPoints)
            outlinePaint.color = ContextCompat.getColor(this@MainActivity, R.color.accent)
            outlinePaint.strokeWidth = 9f
        }
        map.overlays.add(routeLine)

        // 起终点与途经点标记
        gcjGeoPoints.forEachIndexed { idx, gp ->
            val m = Marker(map).apply {
                position = gp
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = when (idx) {
                    0 -> "起点 #1"
                    gcjGeoPoints.lastIndex -> "终点 #${idx + 1}"
                    else -> "航点 #${idx + 1}"
                }
            }
            routeMarkers.add(m)
            map.overlays.add(m)
        }
        map.invalidate()
    }

    private fun refreshRouteSummary() {
        if (routePoints.size < 2) {
            tvRouteSummary.text = "已选 ${routePoints.size} 个航点。请在地图上继续点击添加（至少 2 个点），或导入 GPX。"
            return
        }
        val dist = (0 until routePoints.lastIndex).sumOf { i ->
            CoordTransform.distanceMeters(
                routePoints[i].lat, routePoints[i].lon,
                routePoints[i + 1].lat, routePoints[i + 1].lon,
            )
        }
        val spd = etRouteSpeed.text.toString().toFloatOrNull()?.coerceAtLeast(0.3f) ?: 2.8f
        val etaSec = (dist / spd).toInt()
        val distText = if (dist >= 1000) String.format(Locale.US, "%.2f km", dist / 1000.0)
        else String.format(Locale.US, "%.0f m", dist)
        tvRouteSummary.text = "已选 ${routePoints.size} 个航点 · 总长 $distText · 单程约 ${etaSec / 60} 分 ${etaSec % 60} 秒"
    }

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
        val on = swEnable.isChecked || runningRoute
        tvState.text = getString(
            when {
                runningRoute -> R.string.state_route
                on -> R.string.state_on
                else -> R.string.state_off
            }
        )
        tvState.setBackgroundResource(if (on) R.drawable.bg_pill_on else R.drawable.bg_pill_off)
        tvState.setTextColor(
            ContextCompat.getColor(this, if (on) R.color.success else R.color.pill_off_text)
        )
        tvCoordSummary.text = "${etLat.text}, ${etLon.text} (WGS-84)"
    }

    private fun selectedCoordSys(): CoordTransform.CoordSys = when (rgCoordSys.checkedRadioButtonId) {
        R.id.rbGcj02 -> CoordTransform.CoordSys.GCJ02
        R.id.rbBd09 -> CoordTransform.CoordSys.BD09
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
        val enabled = swEnable.isChecked

        // 输入转换完成后统一回显为 WGS-84，避免二次点击重复转换
        if (selectedCoordSys() != CoordTransform.CoordSys.WGS84) {
            etLat.setText(String.format(Locale.US, "%.6f", lat))
            etLon.setText(String.format(Locale.US, "%.6f", lon))
            rgCoordSys.check(R.id.rbWgs84)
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
        if (RouteService.isRunning) {
            RouteService.stop(this)
        }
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
                    toast("已恢复真实定位，正在校验回包…")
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

    // ---- 路线模拟 ----

    private fun startRoutePlayback() {
        if (routePoints.size < 2) {
            toast("请先在地图上点选至少 2 个航点，或导入 GPX")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        val speed = etRouteSpeed.text.toString().toFloatOrNull()?.coerceIn(0.3f, 80f) ?: 2.8f
        val acc = etAcc.text.toString().toFloatOrNull()?.coerceIn(1f, 50f) ?: 5f
        val alt = etAlt.text.toString().toFloatOrNull() ?: 45f
        val mode = when (rgRouteMode.checkedRadioButtonId) {
            R.id.rbOnce -> RouteService.MODE_ONCE
            R.id.rbPingPong -> RouteService.MODE_PINGPONG
            else -> RouteService.MODE_LOOP
        }
        suppressSwitch = true
        swEnable.isChecked = true
        suppressSwitch = false

        RouteService.start(this, routePoints.toList(), speed, acc, alt, mode)
        refreshHeader()
        toast("路线模拟已启动（后台持续运行）")
    }

    private fun stopRoutePlayback() {
        RouteService.stop(this)
        refreshHeader()
        refreshRouteSummary()
        toast("已停止路线模拟")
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
        redrawRouteOverlay()
        refreshRouteSummary()
        val first = pts.first()
        dropMarker(first.lat, first.lon, pan = true)
        toast("已导入 ${pts.size} 个航点")
    }

    private fun exportGpxToClipboard() {
        if (routePoints.size < 2) {
            toast("当前路线不足 2 个航点")
            return
        }
        val gpx = GpxCodec.export(routePoints)
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("LocSpoof GPX", gpx))
        toast("已复制 GPX（${routePoints.size} 个航点）到剪贴板")
    }

    // ---- 高级策略与诊断 ----

    private fun appendCompatPkg(pkg: String) {
        val cur = etCompatPkgs.text.toString()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (pkg !in cur) cur.add(pkg)
        etCompatPkgs.setText(cur.joinToString(","))
    }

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
                    if (r.isSuccess) "高级策略已保存（即时生效）"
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
                appendLine("版本      : LocSpoof v0.3.0 (API 28+ · 纯 App 架构)")
                appendLine("Root 授权 : ${if (hasRoot) "✓ 可用" else "✗ 未授权或不可用"}")
                appendLine("Xposed框架: ${if (hasLspd) "✓ 已检测到 LSPosed / Vector" else "未在 /data/adb 检测到（VMOS 内置框架可忽略）"}")
                appendLine("总开关    : ${if (eff.enabled) "开" else "关"}")
                appendLine("生效坐标  : ${if (eff.lat != null && eff.lon != null) String.format(Locale.US, "%.6f, %.6f", eff.lat, eff.lon) else "未写入"}")
                appendLine("WiFi 策略 : $wifiLabel")
                appendLine("兼容白名单: ${eff.compatPkgs.ifBlank { "（空）" }}")
                appendLine("拟真/步频 : 漂移=${if (eff.jitter) "开" else "关"}  步频同步=${if (eff.stepSync) "开" else "关"}  自隐藏=${if (eff.hideSelf) "开" else "关"}")
                append("作用域提醒: 仅勾选目标 App + com.air.locspoof，切勿勾选系统框架")
            }
            runOnUiThread { tvStatus.text = report }
        }
    }

    // ---- 收藏与快捷城市 ----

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
        City("重庆", 29.563010, 106.551557),
    )

    private fun populateCities() {
        llCities.removeAllViews()
        for (c in CITIES) {
            llCities.addView(makeChip(c.name) {
                etLat.setText(String.format(Locale.US, "%.6f", c.lat))
                etLon.setText(String.format(Locale.US, "%.6f", c.lon))
                rgCoordSys.check(R.id.rbWgs84)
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
            hint = "地点名称（如 图书馆、公司）"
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
        // 兼容旧版收藏格式 "lat,lon;..."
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
                rgCoordSys.check(R.id.rbWgs84)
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
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
        setBackgroundResource(R.drawable.bg_chip)
        setPadding(28, 12, 28, 12)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = 12 }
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
        // 自动识别「经度在前、纬度在后」（如国内常见 116.397, 39.908）
        val (lat, lon) = if (nums[0] > 90.0 && nums[1] in -90.0..90.0) {
            nums[1] to nums[0]
        } else {
            nums[0] to nums[1]
        }
        etLat.setText(String.format(Locale.US, "%.6f", lat))
        etLon.setText(String.format(Locale.US, "%.6f", lon))
        rgCoordSys.check(R.id.rbGcj02)
        refreshHeader()
        toast("已粘贴（默认选 GCJ-02；如为百度坐标请选 BD-09，标准坐标请选 WGS-84）")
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
