package dev.doppler.speed

import android.graphics.Color
import android.os.Bundle
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.TextureMapView
import com.amap.api.maps.model.Circle
import com.amap.api.maps.model.CircleOptions
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.Polyline
import com.amap.api.maps.model.PolylineOptions
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 高德地图面板：只做三件事——当前位置、精度圈、走过的轨迹。
 * 坐标系：引擎拿到的是 WGS84，高德用的是 GCJ-02，画之前统一转换。
 */
class TrackMap(val view: TextureMapView) {

    private var map: AMap? = null
    private var marker: Marker? = null
    private var circle: Circle? = null
    private var line: Polyline? = null
    private var lastTrackSize = -1
    private var lastPoint: LatLng? = null
    private var zoomed = false
    private var lastLineMs = 0L

    /** 是否跟随当前位置；用户拖动地图后自动关掉 */
    var follow = true

    fun onCreate(b: Bundle?) {
        view.onCreate(b)
        map = view.map
        map?.uiSettings?.apply {
            isZoomControlsEnabled = false
            isCompassEnabled = false
            isScaleControlsEnabled = true
            isRotateGesturesEnabled = false
            isTiltGesturesEnabled = false
        }
        map?.setOnMapTouchListener { follow = false }
    }

    fun onResume() = view.onResume()
    fun onPause() = view.onPause()
    fun onDestroy() = view.onDestroy()
    fun onSave(b: Bundle?) = view.onSaveInstanceState(b)

    fun update(lat: Double, lon: Double, acc: Double, track: List<TrackPoint>) {
        val m = map ?: return
        if (lat.isFinite() && lon.isFinite()) {
            val p = Coord.wgs2gcj(lat, lon)
            if (p != lastPoint) {
                lastPoint = p
                marker?.position = p
                circle?.center = p
                if (acc.isFinite() && acc > 0.0) circle?.radius = acc
                if (follow) {
                    if (!zoomed) {
                        m.moveCamera(CameraUpdateFactory.newLatLngZoom(p, 16.5f))
                        zoomed = true
                    } else {
                        m.moveCamera(CameraUpdateFactory.newLatLng(p))
                    }
                }
            }
            if (marker == null) {
                marker = m.addMarker(
                    MarkerOptions().position(p)
                        .anchor(0.5f, 0.5f)
                        .icon(com.amap.api.maps.model.BitmapDescriptorFactory.defaultMarker(
                            com.amap.api.maps.model.BitmapDescriptorFactory.HUE_RED))
                )
            }
            if (circle == null) {
                circle = m.addCircle(
                    CircleOptions().center(p)
                        .radius(if (acc.isFinite() && acc > 0) acc else 10.0)
                        .strokeWidth(1f)
                        .strokeColor(Color.parseColor("#6638E1B0"))
                        .fillColor(Color.parseColor("#2238E1B0"))
                )
            }
        }

        val now = System.currentTimeMillis()
        if (track.size != lastTrackSize && track.size >= 2 && now - lastLineMs >= 1000L) {
            lastLineMs = now
            val pts = track.map { Coord.wgs2gcj(it.lat, it.lon) }
            if (line == null) {
                line = m.addPolyline(
                    PolylineOptions().addAll(pts)
                        .width(9f)
                        .color(Color.parseColor("#FF38E1B0"))
                )
            } else {
                line?.points = pts
            }
            lastTrackSize = track.size
        }
    }

    fun recenter() {
        follow = true
        val p = lastPoint ?: return
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(p, 16.5f))
    }
}

/** WGS84 ↔ GCJ-02（国内偏移纠偏，火星坐标） */
object Coord {
    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323

    fun wgs2gcj(lat: Double, lon: Double): LatLng {
        if (outOfChina(lat, lon)) return LatLng(lat, lon)
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI)
        dLon = (dLon * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return LatLng(lat + dLat, lon + dLon)
    }

    private fun outOfChina(lat: Double, lon: Double): Boolean =
        lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}
