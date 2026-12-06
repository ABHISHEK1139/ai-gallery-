package com.example.sync

import android.content.Context
import java.io.File
import java.util.Base64

/**
 * Single-source-of-truth exporter for the AI Gallery Home PC Companion.
 *
 * Reads the canonical `pc-companion/app.py` and `pc-companion/dashboard.html` packaged into
 * Android assets (or classpath/repo during JVM unit tests) and embeds `dashboard.html` as
 * base64 inside `app.py` so the exported single Python file is 100% syntax-valid and identical
 * in security/protocol behavior to the standalone PC Companion distribution.
 */
object PcCompanionScriptGenerator {

    private const val ASSET_APP_PY = "pc_companion/app.py"
    private const val ASSET_DASHBOARD_HTML = "pc_companion/dashboard.html"
    private const val EMBED_PLACEHOLDER = "EMBEDDED_DASHBOARD_HTML_B64 = \"\""

    /**
     * Generates a single self-contained, syntax-valid runnable `ai_gallery_pc_companion.py`
     * directly from the canonical `pc-companion/app.py` + `dashboard.html`.
     */
    fun generateRunnablePythonServer(context: Context? = null): String {
        val appPy = loadTextResource(context, ASSET_APP_PY, "pc-companion/app.py")
        val dashboardHtml = loadTextResource(context, ASSET_DASHBOARD_HTML, "pc-companion/dashboard.html")
        val b64 = encodeBase64(dashboardHtml.toByteArray(Charsets.UTF_8))

        return if (appPy.contains(EMBED_PLACEHOLDER)) {
            appPy.replaceFirst(EMBED_PLACEHOLDER, "EMBEDDED_DASHBOARD_HTML_B64 = \"$b64\"")
        } else {
            "$appPy\nEMBEDDED_DASHBOARD_HTML_B64 = \"$b64\"\n"
        }
    }

    private fun encodeBase64(bytes: ByteArray): String {
        return try {
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } catch (_: Throwable) {
            Base64.getEncoder().encodeToString(bytes)
        }
    }

    private fun loadTextResource(context: Context?, assetPath: String, repoRelativePath: String): String {
        if (context != null) {
            try {
                context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { return it.readText() }
            } catch (_: Exception) {
            }
        }
        // Classpath resource (bundled into test resources by syncPcCompanionAssets)
        PcCompanionScriptGenerator::class.java.classLoader
            ?.getResourceAsStream(assetPath)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { return it.readText() }

        // Direct workspace fallback for local JVM unit tests
        val candidates = listOf(
            File(repoRelativePath),
            File("..", repoRelativePath),
            File("../..", repoRelativePath)
        )
        for (candidate in candidates) {
            if (candidate.exists() && candidate.isFile) {
                return candidate.readText(Charsets.UTF_8)
            }
        }
        throw IllegalStateException("Canonical PC Companion source not found: $assetPath")
    }
}
