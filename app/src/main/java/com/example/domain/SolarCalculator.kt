package com.example.domain

import android.graphics.Bitmap
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan

data class DateParseResult(
    val captureTimeRaw: String?,
    val capturedAtUtc: String?,
    val captureDateOnly: String?,
    val source: String
)

data class SolarClassification(
    val phase: String,      // "day" | "golden_hour" | "twilight" | "dusk_dawn" | "night" | "unknown"
    val elevationDeg: Double?,
    val source: String      // "exif_solar" | "visual_fallback" | "unknown"
)

object SolarCalculator {
    private val WHATSAPP_DATE_REGEX = Regex("""(?:IMG|VID|PTT)-(\d{4})(\d{2})(\d{2})-WA\d+""", RegexOption.IGNORE_CASE)
    private val PXL_OR_GENERIC_DATETIME_REGEX = Regex("""(\d{4})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})""")
    private val ISO_DATE_ONLY_REGEX = Regex("""(\d{4})[-_](\d{2})[-_](\d{2})""")

    private val OCR_YMD_REGEX = Regex("""\b((?:19|20)\d{2})[-/. ](0?[1-9]|1[0-2])[-/. ](0?[1-9]|[12]\d|3[01])\b""")
    private val OCR_DMY_REGEX = Regex("""\b(0?[1-9]|[12]\d|3[01])[-/. ](0?[1-9]|1[0-2])[-/. ]((?:19|20)\d{2})\b""")
    private val ALBUM_YEAR_REGEX = Regex("""\b((?:199\d|20[0-3]\d))\b""")

    /**
     * Parses date/time strictly preserving precision.
     * WhatsApp filenames (e.g. IMG-20241114-WA0003.jpg) provide ONLY a date (`captureDateOnly`),
     * leaving `capturedAtUtc = null` so the app NEVER invents midnight and misclassifies daytime shots as night.
     */
    fun parseFilenameDateFallback(displayName: String): DateParseResult? {
        val waMatch = WHATSAPP_DATE_REGEX.find(displayName)
        if (waMatch != null) {
            val (y, m, d) = waMatch.destructured
            if (isValidCalendarDate(y.toInt(), m.toInt(), d.toInt())) {
                return DateParseResult(
                    captureTimeRaw = "$y-$m-$d",
                    capturedAtUtc = null,
                    captureDateOnly = "$y-$m-$d",
                    source = "filename_date_only"
                )
            }
        }
        val pxlMatch = PXL_OR_GENERIC_DATETIME_REGEX.find(displayName)
        if (pxlMatch != null) {
            val (y, m, d) = pxlMatch.destructured
            if (isValidCalendarDate(y.toInt(), m.toInt(), d.toInt())) {
                return DateParseResult(
                    captureTimeRaw = "$y-$m-$d",
                    capturedAtUtc = null,
                    captureDateOnly = "$y-$m-$d",
                    source = "filename_date_only"
                )
            }
        }
        val isoDateMatch = ISO_DATE_ONLY_REGEX.find(displayName)
        if (isoDateMatch != null) {
            val (y, m, d) = isoDateMatch.destructured
            if (isValidCalendarDate(y.toInt(), m.toInt(), d.toInt())) {
                return DateParseResult(
                    captureTimeRaw = "$y-$m-$d",
                    capturedAtUtc = null,
                    captureDateOnly = "$y-$m-$d",
                    source = "filename_date_only"
                )
            }
        }
        return null
    }

    /**
     * Extracts printed date-stamps from old digital camera photos or printed restaurant/utility bills
     * (e.g. "14 08 2006", "2008/05/12", "14-08-2006"). Strictly date-only — never invents midnight.
     */
    fun parseOcrPrintedDateStamp(ocrText: String): DateParseResult? {
        if (ocrText.isBlank()) return null
        OCR_YMD_REGEX.find(ocrText)?.let { m ->
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            if (isValidCalendarDate(y, mo, d)) {
                val iso = "%04d-%02d-%02d".format(y, mo, d)
                return DateParseResult(iso, null, iso, "ocr_datestamp")
            }
        }
        OCR_DMY_REGEX.find(ocrText)?.let { m ->
            val d = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val y = m.groupValues[3].toInt()
            if (isValidCalendarDate(y, mo, d)) {
                val iso = "%04d-%02d-%02d".format(y, mo, d)
                return DateParseResult(iso, null, iso, "ocr_datestamp")
            }
        }
        return null
    }

    /**
     * Approximate year hint from an album/folder name like "Goa 2018" when EXIF and filename dates are absent.
     */
    fun parseAlbumYearFallback(albumName: String): DateParseResult? {
        val m = ALBUM_YEAR_REGEX.find(albumName) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        if (y !in 1990..2039) return null
        val approx = "%04d-01-01".format(y)
        return DateParseResult(approx, null, approx, "album_year_approx")
    }

    /**
     * Rough day/night estimate from EXIF local clock hour ONLY when GPS coordinates are missing
     * (e.g. older cameras/phones with GPS disabled). Never used on date-only strings.
     */
    fun classifyFromLocalClockHour(exifDateTimeRaw: String?): SolarClassification {
        if (exifDateTimeRaw.isNullOrBlank()) return SolarClassification("unknown", null, "unknown")
        val m = Regex("""^\d{4}[:-]\d{2}[:-]\d{2}[ T](\d{2}):(\d{2})""").find(exifDateTimeRaw.trim())
            ?: return SolarClassification("unknown", null, "unknown")
        val hour = m.groupValues[1].toIntOrNull() ?: return SolarClassification("unknown", null, "unknown")
        val phase = when (hour) {
            in 20..23, in 0..4 -> "night"
            5, 19 -> "twilight"
            6, 18 -> "golden_hour"
            in 7..17 -> "day"
            else -> "unknown"
        }
        return SolarClassification(
            phase = phase,
            elevationDeg = null,
            source = if (phase == "unknown") "unknown" else "exif_clock_fallback"
        )
    }

    /**
     * Pure Kotlin NOAA solar elevation calculation (in degrees) from UTC date/time and coordinates.
     * Inputs: year, month (1..12), day (1..31), utcHourDecimal (0.0..24.0), latDeg, lonDeg.
     */
    fun computeSolarElevationDeg(
        year: Int,
        month: Int,
        day: Int,
        utcHourDecimal: Double,
        latDeg: Double,
        lonDeg: Double
    ): Double {
        require(isValidCalendarDate(year, month, day)) { "Invalid date: $year-$month-$day" }
        require(utcHourDecimal in 0.0..24.0) { "Invalid utcHourDecimal: $utcHourDecimal" }
        require(latDeg in -90.0..90.0 && lonDeg in -180.0..180.0) { "Invalid coordinates: ($latDeg, $lonDeg)" }
        val jd = julianDay(year, month, day, utcHourDecimal)
        val t = (jd - 2451545.0) / 36525.0

        val geomMeanLongSun = (280.46646 + t * (36000.76983 + t * 0.0003032)) % 360.0
        val geomMeanAnomSun = 357.52911 + t * (35999.05029 - 0.0001537 * t)
        val eccentEarthOrbit = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)

        val anomRad = Math.toRadians(geomMeanAnomSun)
        val sunEqOfCtr = sin(anomRad) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            sin(2 * anomRad) * (0.019993 - 0.000101 * t) +
            sin(3 * anomRad) * 0.000289

        val sunTrueLong = geomMeanLongSun + sunEqOfCtr
        val omega = 125.04 - 1934.136 * t
        val sunAppLong = sunTrueLong - 0.00569 - 0.00478 * sin(Math.toRadians(omega))

        val meanObliqEcliptic = 23.0 + (26.0 + ((21.448 - t * (46.815 + t * (0.00059 - t * 0.001813)))) / 60.0) / 60.0
        val obliqCorr = meanObliqEcliptic + 0.00256 * cos(Math.toRadians(omega))
        val obliqRad = Math.toRadians(obliqCorr)
        val appLongRad = Math.toRadians(sunAppLong)

        val sunDeclinRad = asin(sin(obliqRad) * sin(appLongRad))

        val y = tan(obliqRad / 2.0) * tan(obliqRad / 2.0)
        val l0Rad = Math.toRadians(geomMeanLongSun)
        val eqOfTimeMin = 4.0 * Math.toDegrees(
            y * sin(2 * l0Rad) -
                2 * eccentEarthOrbit * sin(anomRad) +
                4 * eccentEarthOrbit * y * sin(anomRad) * cos(2 * l0Rad) -
                0.5 * y * y * sin(4 * l0Rad) -
                1.25 * eccentEarthOrbit * eccentEarthOrbit * sin(2 * anomRad)
        )

        val trueSolarTimeMin = ((utcHourDecimal * 60.0) + eqOfTimeMin + 4.0 * lonDeg) % 1440.0
        val normalizedSolarMin = if (trueSolarTimeMin < 0) trueSolarTimeMin + 1440.0 else trueSolarTimeMin
        val hourAngleDeg = normalizedSolarMin / 4.0 - 180.0

        val latRad = Math.toRadians(latDeg)
        val haRad = Math.toRadians(hourAngleDeg)
        val cosZenith = (sin(latRad) * sin(sunDeclinRad) + cos(latRad) * cos(sunDeclinRad) * cos(haRad))
            .coerceIn(-1.0, 1.0)
        val zenithDeg = Math.toDegrees(acos(cosZenith))
        return 90.0 - zenithDeg
    }

    fun classifyFromElevation(elevationDeg: Double): SolarClassification {
        val phase = when {
            elevationDeg > 6.0 -> "day"
            elevationDeg > 0.0 -> "golden_hour"
            elevationDeg >= -6.0 -> "twilight"
            elevationDeg >= -18.0 -> "dusk_dawn"
            else -> "night"
        }
        return SolarClassification(phase = phase, elevationDeg = elevationDeg, source = "exif_solar")
    }

    /**
     * Parses an ISO-8601 UTC timestamp like "2024-11-14T18:00:00Z" together with (lat, lon).
     * Returns "unknown" if timestamp or coordinates are missing (never invents midnight!).
     */
    fun classifyFromUtcAndCoords(utcIso: String?, lat: Double?, lon: Double?): SolarClassification {
        if (utcIso.isNullOrBlank() || lat == null || lon == null) {
            return SolarClassification("unknown", null, "unknown")
        }
        val match = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?(?:\.\d+)?Z$""").matchEntire(utcIso.trim())
            ?: return SolarClassification("unknown", null, "unknown")
        val y = match.groupValues[1].toInt()
        val m = match.groupValues[2].toInt()
        val d = match.groupValues[3].toInt()
        val hh = match.groupValues[4].toInt()
        val mm = match.groupValues[5].toInt()
        val ss = match.groupValues[6].toIntOrNull() ?: 0
        if (!isValidCalendarDate(y, m, d) || hh !in 0..23 || mm !in 0..59 || ss !in 0..59 ||
            lat !in -90.0..90.0 || lon !in -180.0..180.0
        ) {
            return SolarClassification("unknown", null, "unknown")
        }
        val utcHours = hh + mm / 60.0 + ss / 3600.0
        val elevation = computeSolarElevationDeg(y, m, d, utcHours, lat, lon)
        return classifyFromElevation(elevation)
    }

    /**
     * Visual luminance fallback ONLY when EXIF solar data is unavailable and an image bitmap is analyzed.
     * Clearly tagged `solar_source = "visual_fallback"` so search evidence distinguishes visual estimates
     * from true measured GPS + timestamp lighting.
     */
    fun classifyFromBitmapLuminance(bitmap: Bitmap): SolarClassification {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return SolarClassification("unknown", null, "unknown")
        }
        val sampleW = 32
        val sampleH = 32
        val scaled = Bitmap.createScaledBitmap(bitmap, sampleW, sampleH, true)
        var totalY = 0.0
        var topSkyY = 0.0
        var topCount = 0
        val totalPixels = sampleW * sampleH
        for (y in 0 until sampleH) {
            for (x in 0 until sampleW) {
                val p = scaled.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = 0.299 * r + 0.587 * g + 0.114 * b
                totalY += lum
                if (y < sampleH / 3) {
                    topSkyY += lum
                    topCount++
                }
            }
        }
        if (scaled !== bitmap) scaled.recycle()
        val meanLum = totalY / totalPixels
        val skyLum = if (topCount > 0) topSkyY / topCount else meanLum
        val phase = when {
            meanLum < 52.0 && skyLum < 58.0 -> "night"
            meanLum > 142.0 && skyLum > 155.0 -> "day"
            else -> "unknown"
        }
        return SolarClassification(
            phase = phase,
            elevationDeg = null,
            source = if (phase == "unknown") "unknown" else "visual_fallback"
        )
    }

    private fun julianDay(year: Int, month: Int, day: Int, utcHourDecimal: Double): Double {
        var y = year
        var m = month
        if (m <= 2) {
            y -= 1
            m += 12
        }
        val a = floor(y / 100.0)
        val b = 2.0 - a + floor(a / 4.0)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + day + utcHourDecimal / 24.0 + b - 1524.5
    }

    private fun isValidCalendarDate(year: Int, month: Int, day: Int): Boolean {
        if (year !in 1970..2100 || month !in 1..12 || day < 1) return false
        val maxDay = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
            else -> return false
        }
        return day <= maxDay
    }
}
