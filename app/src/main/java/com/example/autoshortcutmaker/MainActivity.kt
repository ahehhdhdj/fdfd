package com.example.autoshortcutmaker

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val customIcons = mutableListOf<CustomIconEntry>()
    private val appIconCache = mutableMapOf<String, Bitmap>()
    private val appForegroundCache = mutableMapOf<String, Bitmap>()
    private val matchedIconByPackage = mutableMapOf<String, CustomIconEntry>()

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null

        val uris: Array<Uri>? = when {
            result.resultCode != Activity.RESULT_OK -> null
            result.data?.clipData != null -> {
                val clip = result.data!!.clipData!!
                Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            }
            result.data?.data != null -> arrayOf(result.data!!.data!!)
            else -> null
        }

        if (!uris.isNullOrEmpty()) {
            importUrisInternal(uris)
            webView.post {
                webView.evaluateJavascript("if (window.refreshAll) window.refreshAll();", null)
            }
        }

        callback?.onReceiveValue(uris)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Выберите иконки из галереи"))
                    return true
                }
            }
            addJavascriptInterface(Bridge(), "AndroidBridge")
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    fun colorToHex(colorInt: Int): String {
        val unsignedLong = colorInt.toLong() and 0xFFFFFFFFL
        return java.lang.Long.toHexString(unsignedLong).padStart(8, '0')
    }

    private fun drawableToCleanBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 192
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 192
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun extractForegroundBitmap(drawable: Drawable): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && drawable is AdaptiveIconDrawable) {
            val fg = drawable.foreground
            if (fg != null) {
                return drawableToCleanBitmap(fg)
            }
        }
        return drawableToCleanBitmap(drawable)
    }

    private fun bitmapToBase64Png(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun decodeBitmapFromUri(uri: Uri): Bitmap? {
        return try {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)?.let { raw ->
                    IconMatcher.prepareCustomIcon(raw, 192)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {
        }
        val last = uri.lastPathSegment ?: "icon"
        return last.substringAfterLast('/').substringAfterLast(':')
    }

    private fun importUrisInternal(uris: Array<Uri>): Int {
        var added = 0
        for (uri in uris) {
            val bmp = decodeBitmapFromUri(uri) ?: continue
            val rawName = resolveDisplayName(uri)
            val normName = IconMatcher.normalizeKey(rawName.substringBeforeLast('.'))
            val (shapeSig, edgeSig) = IconMatcher.buildForegroundSignatures(bmp)
            val entry = CustomIconEntry(
                id = UUID.randomUUID().toString(),
                normalizedName = normName,
                bitmap = bmp,
                shapeSignature = shapeSig,
                edgeSignature = edgeSig
            )
            customIcons.add(entry)
            added++
        }
        if (added > 0) {
            rematchAllApps()
        }
        return added
    }

    private fun loadLaunchableApps(): List<AppItem> {
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = packageManager.queryIntentActivities(mainIntent, 0)
        return resolveInfos
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                val label = info.loadLabel(packageManager)?.toString() ?: pkg
                val rawDrawable by lazy { info.loadIcon(packageManager) }
                val iconBmp = appIconCache.getOrPut(pkg) {
                    drawableToCleanBitmap(rawDrawable)
                }
                val fgBmp = appForegroundCache.getOrPut(pkg) {
                    extractForegroundBitmap(rawDrawable)
                }
                AppItem(packageName = pkg, label = label, icon = iconBmp, foregroundIcon = fgBmp)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    private fun rematchAllApps() {
        matchedIconByPackage.clear()
        val usedIds = mutableSetOf<String>()
        val apps = loadLaunchableApps()

        for (app in apps) {
            val match = IconMatcher.matchIconForApp(
                packageName = app.packageName,
                appLabel = app.label,
                appIcon = app.foregroundIcon,
                candidates = customIcons,
                usedIconIds = usedIds
            )
            if (match != null) {
                matchedIconByPackage[app.packageName] = match
            }
        }
    }

    private fun createPinnedShortcut(packageName: String, customLabel: String?): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            return false
        }
        val apps = loadLaunchableApps()
        val app = apps.firstOrNull { it.packageName == packageName } ?: return false
        val label = customLabel?.takeIf { it.isNotBlank() } ?: app.label

        val chosenBitmap = matchedIconByPackage[packageName]?.bitmap ?: app.icon
        val cleanBitmap = chosenBitmap.copy(Bitmap.Config.ARGB_8888, false)

        val proxyIntent = Intent(this, LaunchProxyActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(LaunchProxyActivity.EXTRA_TARGET_PACKAGE, packageName)
        }

        val shortcutId = "shortcut_${packageName}_${UUID.randomUUID()}"
        val shortcutInfo = ShortcutInfoCompat.Builder(this, shortcutId)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(IconCompat.createWithBitmap(cleanBitmap))
            .setIntent(proxyIntent)
            .build()

        return ShortcutManagerCompat.requestPinShortcut(this, shortcutInfo, null)
    }

    private data class AppItem(
        val packageName: String,
        val label: String,
        val icon: Bitmap,
        val foregroundIcon: Bitmap
    )

    inner class Bridge {
        @JavascriptInterface
        fun getAppsJson(): String {
            val apps = loadLaunchableApps()
            val arr = JSONArray()
            for (app in apps) {
                val matched = matchedIconByPackage[app.packageName]
                val previewBitmap = matched?.bitmap ?: app.icon
                val obj = JSONObject().apply {
                    put("packageName", app.packageName)
                    put("label", app.label)
                    put("matchedIconId", matched?.id ?: JSONObject.NULL)
                    put("matchedIconName", matched?.normalizedName ?: JSONObject.NULL)
                    put("iconBase64", bitmapToBase64Png(previewBitmap))
                }
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun importIconsFromUris(urisJson: String): String {
            val arr = JSONArray(urisJson)
            val uris = (0 until arr.length())
                .mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                .map { Uri.parse(it) }
                .toTypedArray()
            return importUrisInternal(uris).toString()
        }

        @JavascriptInterface
        fun assignIconToApp(packageName: String, iconId: String?): Boolean {
            if (iconId.isNullOrBlank()) {
                matchedIconByPackage.remove(packageName)
                return true
            }
            val icon = customIcons.firstOrNull { it.id == iconId } ?: return false
            matchedIconByPackage[packageName] = icon
            return true
        }

        @JavascriptInterface
        fun getCustomIconsJson(): String {
            val arr = JSONArray()
            for (icon in customIcons) {
                arr.put(
                    JSONObject().apply {
                        put("id", icon.id)
                        put("name", icon.normalizedName)
                        put("iconBase64", bitmapToBase64Png(icon.bitmap))
                    }
                )
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun pinShortcut(packageName: String, customLabel: String?): Boolean {
            return runOnUiThreadResult {
                createPinnedShortcut(packageName, customLabel)
            }
        }
    }

    private fun <T> runOnUiThreadResult(block: () -> T): T {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return block()
        }
        var result: T? = null
        val lock = Object()
        runOnUiThread {
            result = block()
            synchronized(lock) { lock.notify() }
        }
        synchronized(lock) {
            lock.wait()
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
