package com.air.locspoof

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 免 API Key 地名 / 地标 / 坐标搜索。
 *
 * 优先级：
 * 1. 若输入直接包含一对经纬度，立即解析返回；
 * 2. 在线查询公开地理编码接口（OpenStreetMap Nominatim，返回标准 WGS-84，无需 Key），
 *    失败时回退 Photon (Komoot)；
 * 3. 本地内置常见城市与地标库兜底，断网时依旧秒响应。
 */
object PlaceSearch {

    data class PlaceResult(
        val name: String,
        val detail: String,
        val lat: Double,
        val lon: Double,
    )

    private val OFFLINE_PLACES = listOf(
        PlaceResult("北京 · 天安门广场", "北京市东城区（WGS-84）", 39.908722, 116.397499),
        PlaceResult("北京 · 中关村", "北京市海淀区", 39.981650, 116.316850),
        PlaceResult("北京 · 奥林匹克公园", "北京市朝阳区", 40.002260, 116.390680),
        PlaceResult("上海 · 人民广场", "上海市黄浦区", 31.230416, 121.473701),
        PlaceResult("上海 · 陆家嘴", "上海市浦东新区", 31.239910, 121.503780),
        PlaceResult("上海 · 虹桥枢纽", "上海市闵行区", 31.194850, 121.320810),
        PlaceResult("杭州 · 西湖", "浙江省杭州市西湖区", 30.259110, 120.148620),
        PlaceResult("杭州 · 钱江新城", "浙江省杭州市上城区", 30.247020, 120.212510),
        PlaceResult("南京 · 新街口", "江苏省南京市秦淮区", 32.041710, 118.784540),
        PlaceResult("南京 · 玄武湖", "江苏省南京市玄武区", 32.075620, 118.798750),
        PlaceResult("武汉 · 江汉路", "湖北省武汉市江岸区", 30.583280, 114.292910),
        PlaceResult("武汉 · 光谷广场", "湖北省武汉市洪山区", 30.507280, 114.403910),
        PlaceResult("广州 · 珠江新城", "广东省广州市天河区", 23.119280, 113.321210),
        PlaceResult("广州 · 天河体育中心", "广东省广州市天河区", 23.139520, 113.320410),
        PlaceResult("深圳 · 市民中心", "广东省深圳市福田区", 22.543096, 114.057865),
        PlaceResult("深圳 · 南山科技园", "广东省深圳市南山区", 22.540940, 113.948760),
        PlaceResult("成都 · 春熙路", "四川省成都市锦江区", 30.656180, 104.081520),
        PlaceResult("成都 · 天府广场", "四川省成都市青羊区", 30.657820, 104.065740),
        PlaceResult("西安 · 钟楼", "陕西省西安市碑林区", 34.259280, 108.947950),
        PlaceResult("西安 · 大雁塔", "陕西省西安市雁塔区", 34.218280, 108.964750),
        PlaceResult("重庆 · 解放碑", "重庆市渝中区", 29.557210, 106.577130),
    )

    fun search(query: String): List<PlaceResult> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        // 1) 直接输入坐标对
        val nums = Regex("""-?\d{1,3}\.\d{3,}""").findAll(q)
            .mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (nums.size >= 2) {
            val (lat, lon) = if (nums[0] > 90.0 && nums[1] in -90.0..90.0) {
                nums[1] to nums[0]
            } else {
                nums[0] to nums[1]
            }
            if (lat in -90.0..90.0 && lon in -180.0..180.0) {
                return listOf(PlaceResult("直接定位坐标", "$lat, $lon (WGS-84)", lat, lon))
            }
        }

        val results = mutableListOf<PlaceResult>()

        // 2) 在线 Nominatim（返回标准 WGS-84）
        runCatching { queryNominatim(q) }.getOrNull()?.let { results.addAll(it) }

        // 3) 若 Nominatim 无结果，尝试 Photon 公共地理编码
        if (results.isEmpty()) {
            runCatching { queryPhoton(q) }.getOrNull()?.let { results.addAll(it) }
        }

        // 4) 本地内置库匹配补充
        val localHits = OFFLINE_PLACES.filter {
            it.name.contains(q, ignoreCase = true) || it.detail.contains(q, ignoreCase = true)
        }
        for (hit in localHits) {
            if (results.none { CoordTransform.distanceMeters(it.lat, it.lon, hit.lat, hit.lon) < 200.0 }) {
                results.add(hit)
            }
        }

        return results.take(8)
    }

    private fun queryNominatim(q: String): List<PlaceResult> {
        val encoded = URLEncoder.encode(q, "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search?q=$encoded&format=json&limit=6&accept-language=zh-CN"
        val body = httpGet(url) ?: return emptyList()
        val arr = JSONArray(body)
        val out = ArrayList<PlaceResult>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val lat = obj.optString("lat").toDoubleOrNull() ?: continue
            val lon = obj.optString("lon").toDoubleOrNull() ?: continue
            val disp = obj.optString("display_name")
            val name = obj.optString("name").ifBlank { disp.substringBefore(",") }
            out.add(PlaceResult(name, disp, lat, lon))
        }
        return out
    }

    private fun queryPhoton(q: String): List<PlaceResult> {
        val encoded = URLEncoder.encode(q, "UTF-8")
        val url = "https://photon.komoot.io/api/?q=$encoded&limit=6"
        val body = httpGet(url) ?: return emptyList()
        val feats = JSONObject(body).optJSONArray("features") ?: return emptyList()
        val out = ArrayList<PlaceResult>(feats.length())
        for (i in 0 until feats.length()) {
            val f = feats.getJSONObject(i)
            val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            val lon = coords.optDouble(0, Double.NaN)
            val lat = coords.optDouble(1, Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            val prop = f.optJSONObject("properties") ?: JSONObject()
            val name = prop.optString("name").ifBlank { q }
            val detail = listOfNotNull(
                prop.optString("country").takeIf { it.isNotBlank() },
                prop.optString("state").takeIf { it.isNotBlank() },
                prop.optString("city").takeIf { it.isNotBlank() },
                prop.optString("street").takeIf { it.isNotBlank() },
            ).joinToString(" · ").ifBlank { String.format("%.5f, %.5f", lat, lon) }
            out.add(PlaceResult(name, detail, lat, lon))
        }
        return out
    }

    private fun httpGet(urlStr: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", "locationmask-Android/0.5 (https://github.com/AIR-pixel/locationmask)")
        }
        return try {
            if (conn.responseCode != 200) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            conn.disconnect()
        }
    }
}
