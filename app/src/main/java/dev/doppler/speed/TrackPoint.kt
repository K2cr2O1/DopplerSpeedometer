package dev.doppler.speed

/**
 * 轨迹点。用 WGS84 经纬度 —— 这一点很关键：OSM / CARTO 的瓦片本身就是 WGS84（Web Mercator），
 * 和 GPS 原始输出同一套坐标系，不需要 GCJ-02 纠偏；国内地图厂商的瓦片才需要偏移。
 */
data class TrackPoint(val lat: Double, val lon: Double, val tMs: Long)
