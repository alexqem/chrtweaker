package com.alexqem.chr.core.sensors

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import java.util.Locale

data class PidSpec(
    val name: String,
    val pidHex: String,
    val expectedBytes: Int,
    val rawBytes: Int = expectedBytes,
    val preOffset: Double = 0.0,
    val mul: Double = 1.0,
    val div: Double = 1.0,
    val offset: Double = 0.0,
    val unit: String = "",
    val ecu: String = "0x7DF",
    val poll: Boolean = true
)

object Sensors {

    private data class PidJsonItem(
        @SerializedName("name") val name: String,
        @SerializedName("pid") val pid: String,
        @SerializedName("bytes") val bytes: Int,
        @SerializedName("raw_bytes") val rawBytes: Int? = null,
        @SerializedName("pre_offset") val preOffset: Double = 0.0,
        @SerializedName("mul") val mul: Double = 1.0,
        @SerializedName("div") val div: Double = 1.0,
        @SerializedName("offset") val offset: Double = 0.0,
        @SerializedName("unit") val unit: String = "",
        @SerializedName("ecu") val ecu: String = "0x7DF",
        @SerializedName("poll") val poll: Boolean = true
    )

    private val DEFAULT_SPECS: List<PidSpec> = listOf(
        PidSpec("rpm", "0C", 2, 2, 0.0, 1.0, 4.0, 0.0, "rpm"),
        PidSpec("speed", "0D", 1, 1, 0.0, 1.0, 1.0, 0.0, "km/h"),
        PidSpec("coolant", "05", 1, 1, 0.0, 1.0, 1.0, -40.0, "C"),
        PidSpec("oil_temp", "5C", 1, 1, 0.0, 1.0, 1.0, -40.0, "C"),
        PidSpec("iat", "0F", 1, 1, 0.0, 1.0, 1.0, -40.0, "C"),
        PidSpec("baro", "33", 1, 1, 0.0, 1.0, 1.0, 0.0, "kPa"),
        PidSpec("maf", "10", 2, 2, 0.0, 1.0, 100.0, 0.0, "g/s"),
        PidSpec("load", "04", 1, 1, 0.0, 100.0, 255.0, 0.0, "%"),
        PidSpec("stft", "06", 1, 1, -128.0, 100.0, 128.0, 0.0, "%"),
        PidSpec("ltft", "07", 1, 1, -128.0, 100.0, 128.0, 0.0, "%"),
        PidSpec("fuel_status", "03", 2, 1, 0.0, 1.0, 1.0, 0.0, ""),
        PidSpec("catalyst", "3C", 2, 2, 0.0, 1.0, 10.0, 0.0, "C"),
        PidSpec("timing", "0E", 1, 1, -128.0, 1.0, 2.0, 0.0, "deg"),
        PidSpec("throttle", "45", 1, 1, 0.0, 100.0, 255.0, 0.0, "%"),
        PidSpec("voltage", "42", 2, 2, 0.0, 1.0, 1000.0, 0.0, "V"),
        PidSpec("runtime", "1F", 2, 2, 0.0, 1.0, 1.0, 0.0, "s"),
        PidSpec("cvt_temp", "B4", 2, 2, 0.0, 1.0, 256.0, -40.0, "C", poll = false)
    )

    @Volatile
    private var specsByName: Map<String, PidSpec> = DEFAULT_SPECS.associateBy { it.name }

    @Volatile
    var POLL_LIST: List<PidSpec> = DEFAULT_SPECS.filter { it.poll }
        private set

    fun allSpecs(): List<PidSpec> = specsByName.values.toList()

    fun loadFromAssets(context: Context) {
        runCatching {
            context.assets.open("pids.json").bufferedReader(Charsets.UTF_8).use { reader ->
                loadFromJson(reader.readText())
            }
        }.onFailure { err ->
            Log.e("Sensors", "pids.json missing or unparsable — falling back to built-in defaults", err)
        }
    }

    fun loadFromJson(json: String) {
        val parsed = parseJson(json)
        if (parsed.isNotEmpty()) {
            specsByName = parsed.associateBy { it.name }
            POLL_LIST = parsed.filter { it.poll }
        }
    }

    fun parseJson(json: String): List<PidSpec> {
        val listType = object : TypeToken<List<PidJsonItem>>() {}.type
        val items: List<PidJsonItem> = Gson().fromJson(json, listType) ?: return emptyList()
        return items.map { item ->
            PidSpec(
                name = item.name,
                pidHex = item.pid.uppercase(Locale.US),
                expectedBytes = item.bytes,
                rawBytes = item.rawBytes ?: item.bytes,
                preOffset = item.preOffset,
                mul = item.mul,
                div = item.div,
                offset = item.offset,
                unit = item.unit,
                ecu = item.ecu,
                poll = item.poll
            )
        }
    }

    private fun word16(b0: Int, b1: Int): Int = (b0 shl 8) or b1

    fun decode(name: String, data: List<Int>): Double? {
        if (data.isEmpty()) return null
        val spec = specsByName[name] ?: return null
        if (data.size < spec.rawBytes) return null
        val raw = if (spec.rawBytes == 2) word16(data[0], data[1]) else data[0]
        return ((raw + spec.preOffset) * spec.mul / spec.div) + spec.offset
    }
}
