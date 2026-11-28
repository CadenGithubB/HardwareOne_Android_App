package com.hardwareone.console.ble

import org.json.JSONObject

/**
 * `ring health json` — the R1 ring's live telemetry plus the logging/history state around it.
 *
 * The vitals here are only meaningful while the ring is actually connected to the device, which
 * it cannot be while the phone holds the BLE link. The rest — is logging on, how often it samples,
 * when history last synced — stays true offline and is what the Health page's header reports.
 */
data class HealthStatus(
    val ringConnected: Boolean,
    val setupState: String,
    val hr: Int?,
    val hrv: Int?,
    val spo2: Int?,
    /** Tenths of a degree Celsius, as the device reports it. */
    val tempTenths: Int?,
    val battery: Int?,
    /** Raw wear code: 0 unknown, 1 not worn, 2 worn. */
    val wear: Int?,
    val loggingEnabled: Boolean,
    val loggingActive: Boolean,
    val pollIntervalSec: Int,
    val r1Selected: Boolean,
    val historyState: String,
    val historyStoreAvailable: Boolean,
) {
    val tempCelsius: Double? get() = tempTenths?.let { it / 10.0 }

    companion object {
        fun parse(json: String): HealthStatus? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            // Shape guard — this reply is a flat object, so key presence is the only signal that
            // it is ours and not some other command's JSON that cross-claimed the capture.
            if (!o.has("ringConnected") && !o.has("healthLoggingEnabled")) return null
            fun valued(validKey: String, key: String): Int? =
                if (o.optBoolean(validKey, false)) o.optInt(key) else null
            return HealthStatus(
                ringConnected = o.optBoolean("ringConnected", false),
                setupState = o.optString("setupState", "unknown"),
                hr = valued("hrValid", "hr"),
                hrv = valued("hrvValid", "hrv"),
                spo2 = valued("spo2Valid", "spo2"),
                tempTenths = valued("tempValid", "tempTenths"),
                battery = valued("batteryValid", "battery"),
                wear = valued("wearValid", "wear"),
                loggingEnabled = o.optBoolean("healthLoggingEnabled", false),
                loggingActive = o.optBoolean("healthLoggingActive", false),
                pollIntervalSec = o.optInt("healthLoggingPollIntervalSec", 0),
                r1Selected = o.optBoolean("healthLoggingR1Selected", false),
                historyState = o.optString("historyState", "idle"),
                historyStoreAvailable = o.optBoolean("historyStoreAvailable", false),
            )
        }
    }
}

/** One logged row: whatever r1 columns were present, at the row's timestamp. */
data class HealthSample(
    /** Raw first-column timestamp text, as written by the device. */
    val time: String,
    val connected: Boolean,
    val hr: Int?,
    val hrv: Int?,
    val spo2: Int?,
    val tempC: Double?,
    val battery: Int?,
    val wear: Int?,
)

/**
 * A health log from the device's sensor logger (found by [HealthLogFiles]), parsed into ring samples.
 *
 * **Columns are resolved from the header, never assumed.** The log's shape depends on the device's
 * sensor-log mask, so `r1_hr` sits at a different index depending on whether thermal/ToF/GPS are
 * also being logged — and `r1_temp` sits *between* spo2 and battery rather than at the end. Index
 * assumptions would silently mislabel data rather than fail.
 *
 * Rows without any r1 reading are dropped: with several sensors in the mask, most rows carry no
 * ring data at all and would otherwise render as gaps.
 */
data class HealthLog(val samples: List<HealthSample>) {

    companion object {
        private const val COL_TIME_FALLBACK = 0

        /**
         * @param text CSV text. May begin mid-row when read from a file tail, in which case
         *   [headerLine] carries the real header read separately from offset 0.
         */
        fun parse(text: String, headerLine: String? = null): HealthLog {
            val lines = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
            if (lines.isEmpty() && headerLine == null) return HealthLog(emptyList())

            val header = (headerLine ?: lines.firstOrNull())?.takeIf { it.contains("r1_") }
                ?: return HealthLog(emptyList()) // no ring columns in this log at all
            val cols = header.split(',').map { it.trim().lowercase() }
            fun idx(name: String) = cols.indexOf(name).takeIf { it >= 0 }

            val iTime = idx("time") ?: idx("timestamp") ?: COL_TIME_FALLBACK
            val iConn = idx("r1_connected")
            val iHr = idx("r1_hr")
            val iHrv = idx("r1_hrv")
            val iSpo2 = idx("r1_spo2")
            val iTemp = idx("r1_temp")
            val iBat = idx("r1_battery")
            val iWear = idx("r1_wear")

            // When the header came from a separate read, every line here is data. Otherwise the
            // first line IS the header and must not be parsed as a row.
            val rows = if (headerLine != null) lines else lines.drop(1)

            val out = ArrayList<HealthSample>(rows.size)
            for (row in rows) {
                val f = row.split(',')
                // A row must be as wide as the header or it isn't a whole record: a tail read
                // starts mid-row and a log still being written can end mid-row. Checking only
                // that the hr index exists is NOT enough — a truncated row still has a field at
                // that position, it's just a different column's value, so the reading would be
                // silently mislabelled rather than skipped.
                if (f.size < cols.size) continue
                fun str(i: Int?): String? = i?.let { f.getOrNull(it)?.trim() }?.takeIf {
                    it.isNotEmpty() && it != "-" && !it.equals("nan", ignoreCase = true)
                }
                fun int(i: Int?): Int? = str(i)?.toIntOrNull()
                val hr = int(iHr)
                val hrv = int(iHrv)
                val spo2 = int(iSpo2)
                val temp = str(iTemp)?.toDoubleOrNull()
                val bat = int(iBat)
                if (hr == null && hrv == null && spo2 == null && temp == null && bat == null) continue
                out += HealthSample(
                    time = f.getOrNull(iTime)?.trim().orEmpty(),
                    connected = str(iConn).let { it == "1" || it.equals("true", ignoreCase = true) },
                    hr = hr, hrv = hrv, spo2 = spo2, tempC = temp, battery = bat, wear = int(iWear),
                )
            }
            return HealthLog(out)
        }
    }
}

/**
 * Where the device's health logs live. The logger writes one file per day, or per boot while the
 * clock is unset (System_SensorLogging.cpp):
 *
 *     /logging_captures/sensors/2026-07-27/health-2026-07-27.csv
 *     /logging_captures/sensors/boot-000123/health-boot123-45678.csv
 *
 * so the newest one is found by listing (`files json`), never assumed. While a usable SD card is
 * in, the device writes the same flash-named path under `/sd` instead ([SD_ROOT];
 * System_VFS.cpp, the log tier: "the card first"), so both trees are listed and the newest file
 * across them wins. Sessions that include the ring are sealed at rest by default: such a file
 * starts `#HW1ENC` and can't be parsed here.
 */
object HealthLogFiles {
    const val ROOT = "/logging_captures/sensors"
    /** The same tree on the SD card, where logs go while a card takes writes. */
    const val SD_ROOT = "/sd/logging_captures/sensors"
    /** Both trees, flash first. */
    val ROOTS = listOf(ROOT, SD_ROOT)

    /** The newest `health-*.csv` among [entries] (names carry the date or boot stamp), or null. */
    fun newest(entries: List<FileEntry>): String? =
        entries.filter { !it.isDir && it.name.startsWith("health") && it.name.endsWith(".csv") }
            .map { it.name }
            .maxWithOrNull(compareBy<String> { stampKey(it) }.thenBy { it })

    /**
     * Day folders (`2026-07-27`) newest first, then boot folders (`boot-000123`) highest boot
     * first, as full paths. A boot folder exists only while the clock was unset, and the device
     * moves it onto the day folder once time is learned, so a dated folder is the better guess.
     */
    fun dirsNewestFirst(entries: List<FileEntry>, root: String = ROOT): List<String> {
        val dirs = entries.filter { it.isDir }.map { it.name }
        val days = dirs.filter { Regex("""\d{4}-\d{2}-\d{2}""").matches(it) }.sortedDescending()
        val boots = dirs.filter { it.startsWith("boot-") }
            .sortedByDescending { it.removePrefix("boot-").toLongOrNull() ?: -1L }
        return (days + boots).map { "$root/$it" }
    }

    /**
     * The newest of several health logs found in different trees (full paths), by the stamp
     * their file names carry — the same order [newest] uses within one folder.
     */
    fun newestPath(paths: List<String>): String? =
        paths.maxWithOrNull(compareBy<String> { stampKey(it.substringAfterLast('/')) }.thenBy { it.substringAfterLast('/') })

    /** True when a log's first bytes are the capture-encryption header. */
    fun isSealed(firstChunk: String): Boolean = firstChunk.trimStart().startsWith("#HW1ENC")

    // Orders `health-boot123-45678.csv` by its numbers, not as text ("boot9" > "boot10").
    private fun stampKey(name: String): String =
        Regex("""\d+""").findAll(name).joinToString("-") { it.value.padStart(12, '0') }
}
