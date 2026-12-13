package com.devinai.app

import android.Manifest
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.URLUtilCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors

internal class WebViewDownloads(private val activity: AppCompatActivity) {
    companion object {
        private const val DEVIN_ORIGIN = "https://app.devin.ai"
        private const val DEVIN_FILE_HOST = "files.devinusercontent.com"
        private const val BRIDGE_NAME = "DevinDownloads"
        private const val MAX_MESSAGE_LENGTH = 96 * 1024
        private const val DEFAULT_MIME_TYPE = "application/octet-stream"
        private val unsafeFileNameCharacters = Regex("""[\p{Cntrl}/\\]""")
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val activeDownloads = mutableMapOf<String, PendingFile>() // Accessed on worker only.
    private var fallbackScript: String? = null
    private val permissionRequests = mutableListOf<(Boolean) -> Unit>()
    private var requestingPermission = false
    private val requestStoragePermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        requestingPermission = false
        val requests = permissionRequests.toList()
        permissionRequests.clear()
        requests.forEach { it(granted) }
    }

    fun install(webView: WebView) {
        webView.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
            enqueueHttp(url, userAgent, disposition, mimeType)
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return

        val script = activity.assets.open("downloads.js").bufferedReader().use { it.readText() }
        val allowedOrigins = setOf(DEVIN_ORIGIN)
        WebViewCompat.addWebMessageListener(webView, BRIDGE_NAME, allowedOrigins) {
            view, message, origin, isMainFrame, reply ->
            if (isMainFrame && origin.toString() == DEVIN_ORIGIN) {
                message.data?.takeIf { it.length <= MAX_MESSAGE_LENGTH }?.let {
                    receiveMessage(view, it, reply)
                }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, script, allowedOrigins)
        } else {
            fallbackScript = script
        }
    }

    fun onPageFinished(webView: WebView, url: String?) {
        val script = fallbackScript ?: return
        val uri = url?.let(Uri::parse) ?: return
        if (uri.scheme == "https" && uri.host == "app.devin.ai" && uri.port in listOf(-1, 443)) {
            webView.evaluateJavascript(script, null)
        }
    }

    fun cancelPageDownloads() {
        permissionRequests.clear()
        worker.execute {
            activeDownloads.values.forEach { it.cancel() }
            activeDownloads.clear()
        }
    }

    fun close() {
        cancelPageDownloads()
        worker.shutdown()
    }

    private fun receiveMessage(webView: WebView, data: String, reply: JavaScriptReplyProxy) {
        val message = try {
            JSONObject(data)
        } catch (_: org.json.JSONException) {
            return
        }
        val id = message.optString("id")
        val action = message.optString("action")
        if (id.isEmpty()) return

        if (action == "https") {
            val url = message.optString("url")
            val uri = Uri.parse(url)
            if (uri.scheme != "https" || uri.host != DEVIN_FILE_HOST) return
            enqueueHttp(url, webView.settings.userAgentString, null, null, message.optString("name"))
            return
        }

        if (action == "start") {
            withStoragePermission { granted ->
                if (granted) writeMessage(id, action, message, reply)
                else reply.postMessage("$id:failed")
            }
        } else {
            writeMessage(id, action, message, reply)
        }
    }

    private fun writeMessage(
        id: String,
        action: String,
        message: JSONObject,
        reply: JavaScriptReplyProxy
    ) {
        worker.execute {
            val accepted = try {
                when (action) {
                    "start" -> {
                        check(id !in activeDownloads)
                        val mimeType = message.optString("mimeType").substringBefore(';').ifBlank {
                            DEFAULT_MIME_TYPE
                        }
                        val fileName = safeName(message.optString("name").ifBlank {
                            URLUtilCompat.guessFileName("https://app.devin.ai/download", null, mimeType)
                        })
                        activeDownloads[id] = openFile(fileName, mimeType)
                    }
                    "write" -> activeDownloads.getValue(id).output.write(
                        Base64.decode(message.getString("chunk"), Base64.NO_WRAP)
                    )
                    "finish" -> {
                        activeDownloads.getValue(id).finish()
                        activeDownloads.remove(id)
                    }
                    "abort" -> activeDownloads.remove(id)?.cancel()
                    else -> error("Unknown download message")
                }
                true
            } catch (_: Exception) {
                activeDownloads.remove(id)?.cancel()
                false
            }
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                reply.postMessage(if (accepted) "$id:ok" else "$id:failed")
                when {
                    action == "finish" && accepted -> toast(R.string.download_saved)
                    action == "abort" -> toast(R.string.download_failed)
                }
            }
        }
    }

    private fun enqueueHttp(
        url: String,
        userAgent: String?,
        disposition: String?,
        mimeType: String?,
        suggestedName: String? = null
    ) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https") {
            toast(R.string.download_failed)
            return
        }
        withStoragePermission { granted ->
            if (!granted) {
                toast(R.string.download_failed)
                return@withStoragePermission
            }
            try {
                val name = safeName(suggestedName?.takeIf { it.isNotBlank() }
                    ?: URLUtilCompat.guessFileName(url, disposition, mimeType))
                val request = DownloadManager.Request(uri).apply {
                    mimeType?.takeIf { it.isNotBlank() }?.let { setMimeType(it) }
                    userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
                    CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
                        addRequestHeader("Cookie", it)
                    }
                    setTitle(name)
                    setDescription(activity.getString(R.string.downloading))
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    // DownloadManager appends this as an encoded URI path.
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, Uri.encode(name))
                }
                val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                manager.enqueue(request)
                toast(R.string.download_started)
            } catch (_: Exception) {
                toast(R.string.download_failed)
            }
        }
    }

    private fun withStoragePermission(action: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            action(true)
            return
        }
        permissionRequests.add(action)
        if (!requestingPermission) {
            requestingPermission = true
            requestStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun openFile(name: String, mimeType: String): PendingFile {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return openMediaStoreFile(name, mimeType)

        val temp = File.createTempFile("download-", ".part", activity.cacheDir)
        return try {
            PendingFile(
                temp.outputStream(),
                publish = {
                    val destination = reserveLegacyFile(name)
                    try {
                        temp.inputStream().use { input ->
                            destination.outputStream().use { input.copyTo(it) }
                        }
                    } catch (e: IOException) {
                        destination.delete()
                        throw e
                    }
                    temp.delete()
                    MediaScannerConnection.scanFile(
                        activity.applicationContext, arrayOf(destination.path), arrayOf(mimeType), null
                    )
                },
                discard = { temp.delete() }
            )
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openMediaStoreFile(name: String, mimeType: String): PendingFile {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        return try {
            PendingFile(
                checkNotNull(resolver.openOutputStream(uri)),
                publish = {
                    val published = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    check(resolver.update(uri, published, null, null) == 1)
                },
                discard = { resolver.delete(uri, null, null) }
            )
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun reserveLegacyFile(name: String): File {
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Downloads unavailable")
        val first = File(directory, name)
        if (first.createNewFile()) return first

        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var copy = 1
        while (true) {
            val candidate = File(directory, "$stem ($copy)$extension")
            if (candidate.createNewFile()) return candidate
            copy++
        }
    }

    private fun safeName(name: String): String =
        name.replace(unsafeFileNameCharacters, "_").trim().trimStart('.').ifBlank { "download" }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private class PendingFile(
        val output: OutputStream,
        private val publish: () -> Unit,
        private val discard: () -> Unit
    ) {
        fun finish() {
            output.close()
            publish()
        }

        fun cancel() {
            runCatching { output.close() }
            runCatching { discard() }
        }
    }
}
