package com.pribadi.navmotor

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.*
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.*
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.*

data class Step(val type: Int, val begin: Int, val street: String) {
    val arrow get() = when (type) {
        in 4..6 -> "⚑"; 9, 18, 23 -> "↗"; 10, 11, 20 -> "➡"; 16, 19, 24 -> "↖"
        14, 15, 21 -> "⬅"; 12, 13 -> "↶"; 26, 27 -> "↻"; else -> "⬆"
    }
    val text get() = when (type) {
        in 4..6 -> "Sampai di tujuan"
        9, 18, 23 -> "Serong kanan"; 10, 11, 20 -> "Belok kanan"
        16, 19, 24 -> "Serong kiri"; 14, 15, 21 -> "Belok kiri"
        12, 13 -> "Putar balik"; 26 -> "Masuk bundaran"; else -> "Lurus"
    } + if (street.isEmpty() || type in 4..6) "" else " ke $street"
}

class MainActivity : Activity(), LocationListener {
    private lateinit var map: MapView
    private lateinit var speed: TextView
    private lateinit var turn: TextView
    private lateinit var info: TextView
    private lateinit var rally: LinearLayout
    private lateinit var tripText: TextView
    private lateinit var stats: TextView
    private lateinit var book: TextView
    private lateinit var tts: TextToSpeech
    private val me by lazy { Marker(map) }
    private var line: Polyline? = null
    private var path = listOf<GeoPoint>()
    private var cum = doubleArrayOf()
    private var steps = listOf<Step>()
    private var here: Location? = null
    private var last: Location? = null
    private var dest: GeoPoint? = null
    private var trip = 0.0
    private var total = 0.0
    private var follow = true
    private var requested = 0L
    private val spoken = HashSet<String>()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Configuration.getInstance().userAgentValue = packageName
        tts = TextToSpeech(this) { tts.language = Locale("id", "ID") }

        val root = LinearLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val side = column()
        side.addView(TextClock(this).apply { textSize = 22f; gravity = Gravity.CENTER; setTextColor(Color.WHITE) })
        speed = label(52f).apply { text = "0" }
        side.addView(speed)
        side.addView(label(14f).apply { text = "km/jam" })
        side.addView(button("Cari") { search() })
        side.addView(row(button("◎") { follow = true },
            button("Rally") { rally.visibility = if (rally.visibility == View.VISIBLE) View.GONE else View.VISIBLE }))
        side.addView(row(button("⏮") { media(KeyEvent.KEYCODE_MEDIA_PREVIOUS) },
            button("⏯") { media(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) },
            button("⏭") { media(KeyEvent.KEYCODE_MEDIA_NEXT) }))
        root.addView(ScrollView(this).apply { addView(side) }, LinearLayout.LayoutParams(dp(180), -1))

        val frame = FrameLayout(this)
        map = MapView(this).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            controller.setZoom(17.5)
            setOnTouchListener { _, _ -> follow = false; false }
        }
        frame.addView(map)
        turn = label(26f).apply { setBackgroundColor(0xDD000000.toInt()); setPadding(20, 16, 20, 16); visibility = View.GONE }
        frame.addView(turn, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        info = label(16f).apply { setBackgroundColor(0xDD000000.toInt()); text = "© OpenStreetMap | Pilih tujuan" }
        info.setOnLongClickListener { stopNav(); true }
        frame.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        rally = column().apply { setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = true }
        tripText = label(56f).apply { setTextColor(Color.YELLOW); text = "0.00" }
        rally.addView(tripText)
        rally.addView(row(button("-10 m") { adjust(-10.0) }, button("Nol") { trip = 0.0; refresh() },
            button("+10 m") { adjust(10.0) }))
        stats = label(16f); rally.addView(stats)
        book = label(22f).apply { gravity = Gravity.START; setPadding(24, 12, 24, 12) }
        rally.addView(book)
        frame.addView(ScrollView(this).apply { addView(rally); isFillViewport = false })
        root.addView(frame, LinearLayout.LayoutParams(0, -1, 1f))
        setContentView(root)
        startGps()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row(vararg v: View) = LinearLayout(this).apply {
        v.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    }
    private fun label(size: Float) = TextView(this).apply { textSize = size; gravity = Gravity.CENTER; setTextColor(Color.WHITE) }
    private fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; minWidth = 0; minimumWidth = 0; setOnClickListener { f() } }
    private fun media(key: Int) {
        val a = getSystemService(AUDIO_SERVICE) as AudioManager
        a.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        a.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
    }
    private fun say(t: String) { tts.speak(t, TextToSpeech.QUEUE_ADD, null, t) }

    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
            return
        }
        (getSystemService(LOCATION_SERVICE) as LocationManager)
            .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
    }
    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startGps() else info.text = "Izin lokasi ditolak"
    }
    override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    override fun onProviderEnabled(p: String) {}
    override fun onProviderDisabled(p: String) { info.text = "Nyalakan GPS" }

    override fun onLocationChanged(l: Location) {
        if (l.accuracy > 50) return
        here = l
        speed.text = (l.speed * 3.6).toInt().toString()
        val p = GeoPoint(l.latitude, l.longitude)
        me.position = p
        if (me !in map.overlays) map.overlays.add(me)
        if (follow) {
            map.controller.setCenter(p)
            if (l.hasBearing() && l.speed > 2) map.mapOrientation = -l.bearing
        }
        val a = last
        if (a != null && l.speed > 1 && l.accuracy < 20) { val d = a.distanceTo(l); trip += d; total += d }
        if (l.accuracy < 20) last = l
        refresh()
        map.invalidate()
    }

    private fun adjust(m: Double) { trip = max(0.0, trip + m); refresh() }
    private fun km(m: Double) = String.format(Locale.US, "%.2f", m / 1000)

    private fun refresh() {
        val l = here
        tripText.text = km(trip)
        stats.text = "TOTAL ${km(total)} km    CAP ${l?.bearing?.toInt() ?: 0}°"
        if (l == null || path.size < 2) return
        var best = Double.MAX_VALUE; var index = 0
        val k = cos(Math.toRadians(l.latitude))
        for (i in 0 until path.size - 1) {
            val ax = (path[i].longitude - l.longitude) * 111320 * k
            val ay = (path[i].latitude - l.latitude) * 111320
            val dx = (path[i + 1].longitude - l.longitude) * 111320 * k - ax
            val dy = (path[i + 1].latitude - l.latitude) * 111320 - ay
            val len = dx * dx + dy * dy
            val t = if (len > 0) (-(ax * dx + ay * dy) / len).coerceIn(0.0, 1.0) else 0.0
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d < best) { best = d; index = i }
        }
        if (best > 60 && System.currentTimeMillis() - requested > 15000) { say("Menghitung ulang rute"); route(); return }
        var n = steps.indexOfFirst { it.begin > index }
        if (n < 0) n = steps.size - 1
        if (n < 0) return
        val s = steps[n]
        val end = min(s.begin, path.size - 1)
        val via = min(index + 1, end)
        val meters = GeoPoint(l.latitude, l.longitude).distanceToAsDouble(path[via]) + cum[end] - cum[via]
        val dist = if (meters < 1000) "${meters.toInt()} m" else "${km(meters)} km"
        turn.text = "${s.arrow}  $dist\n${s.text}"
        turn.visibility = View.VISIBLE
        book.text = steps.drop(n).take(3).joinToString("\n\n") {
            "${it.arrow}  km ${km(cum[min(it.begin, cum.size - 1)])}  ${it.text}"
        }
        val key = "${s.begin}"
        if (meters < 60 && spoken.add(key + "near")) { spoken.add(key + "far"); say(s.text) }
        else if (meters < 300 && spoken.add(key + "far")) say("${meters.toInt() / 10 * 10} meter lagi, ${s.text}")
    }

    private fun search() {
        val input = EditText(this).apply { hint = "Mau ke mana?"; setSingleLine() }
        AlertDialog.Builder(this).setTitle("Tujuan").setView(input)
            .setPositiveButton("Cari") { _, _ -> find(input.text.toString()) }
            .setNegativeButton("Batal", null).show()
    }

    @Suppress("DEPRECATION")
    private fun find(q: String) = thread {
        val found = try { Geocoder(this, Locale("id", "ID")).getFromLocationName(q, 6) ?: emptyList() }
                    catch (e: Exception) { emptyList<Address>() }
        runOnUiThread {
            if (found.isEmpty()) { info.text = "Tidak ditemukan / cek internet"; return@runOnUiThread }
            val names = found.map { it.getAddressLine(0) ?: it.featureName ?: q }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Pilih").setItems(names) { _, i ->
                val g = GeoPoint(found[i].latitude, found[i].longitude)
                AlertDialog.Builder(this).setMessage(names[i])
                    .setPositiveButton("Navigasi") { _, _ -> dest = g; follow = true; route() }
                    .setNeutralButton("Google Maps motor") { _, _ ->
                        val u = Uri.parse("google.navigation:q=${g.latitude},${g.longitude}&mode=l")
                        try { startActivity(Intent(Intent.ACTION_VIEW, u)) }
                        catch (e: Exception) { info.text = "Google Maps tidak ada" }
                    }.show()
            }.show()
        }
    }

    private fun route() {
        val l = here ?: run { info.text = "Menunggu GPS, cari lagi"; return }
        val to = dest ?: return
        requested = System.currentTimeMillis()
        info.text = "Mencari rute..."
        val body = JSONObject()
            .put("locations", JSONArray()
                .put(JSONObject().put("lat", l.latitude).put("lon", l.longitude))
                .put(JSONObject().put("lat", to.latitude).put("lon", to.longitude)))
            .put("costing", "motor_scooter")
            .put("costing_options", JSONObject().put("motor_scooter",
                JSONObject().put("use_primary", 1.0).put("top_speed", 60)))
            .put("units", "kilometers").toString()
        thread {
            try {
                val c = URL("https://valhalla1.openstreetmap.de/route").openConnection() as HttpURLConnection
                c.connectTimeout = 10000; c.readTimeout = 15000; c.doOutput = true
                c.setRequestProperty("User-Agent", "NavMotor-pribadi/1.0")
                c.outputStream.use { it.write(body.toByteArray()) }
                val tripJson = JSONObject(c.inputStream.bufferedReader().readText()).getJSONObject("trip")
                val leg = tripJson.getJSONArray("legs").getJSONObject(0)
                val pts = decode(leg.getString("shape"))
                val m = leg.getJSONArray("maneuvers")
                val list = (0 until m.length()).map {
                    val o = m.getJSONObject(it)
                    Step(o.getInt("type"), o.getInt("begin_shape_index"), o.optJSONArray("street_names")?.optString(0) ?: "")
                }
                val sum = tripJson.getJSONObject("summary")
                runOnUiThread { if (dest == to) show(pts, list, sum.getDouble("length"), sum.getDouble("time")) }
            } catch (e: Exception) {
                runOnUiThread { info.text = "Rute gagal, cek internet lalu cari lagi" }
            }
        }
    }

    private fun show(pts: List<GeoPoint>, list: List<Step>, length: Double, time: Double) {
        path = pts; steps = list; spoken.clear()
        cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + pts[i - 1].distanceToAsDouble(pts[i])
        line?.let { map.overlays.remove(it) }
        line = Polyline().apply { setPoints(pts); outlinePaint.color = Color.BLUE; outlinePaint.strokeWidth = 16f }
        map.overlays.add(0, line)
        info.text = String.format(Locale.US, "© OpenStreetMap | %.1f km, %d menit (tahan untuk selesai)", length, (time / 60).toInt())
        refresh(); map.invalidate()
    }

    private fun stopNav() {
        dest = null; path = emptyList(); steps = emptyList()
        line?.let { map.overlays.remove(it) }
        turn.visibility = View.GONE; book.text = ""
        info.text = "© OpenStreetMap | Pilih tujuan"
        map.invalidate()
    }

    private fun decode(s: String): List<GeoPoint> {
        var i = 0; var lat = 0; var lon = 0
        fun next(): Int {
            var r = 0; var shift = 0; var b: Int
            do { b = s[i++].code - 63; r = r or ((b and 0x1f) shl shift); shift += 5 } while (b >= 0x20 && i < s.length)
            return if (r and 1 != 0) (r shr 1).inv() else r shr 1
        }
        val out = ArrayList<GeoPoint>()
        while (i < s.length) { lat += next(); lon += next(); out.add(GeoPoint(lat / 1e6, lon / 1e6)) }
        return out
    }

    override fun onResume() { super.onResume(); map.onResume() }
    override fun onPause() { super.onPause(); map.onPause() }
    override fun onDestroy() { tts.shutdown(); (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(this); super.onDestroy() }
}
