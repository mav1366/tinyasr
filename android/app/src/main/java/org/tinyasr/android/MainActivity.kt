package org.tinyasr.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.util.UUID

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private var filePicker: ValueCallback<Array<Uri>>? = null
    private var permissionRequest: PermissionRequest? = null
    @Volatile private var pendingSave: PendingSave? = null
    private val stagedFiles = mutableMapOf<String, PendingSave>()

    private data class PendingSave(
        val name: String,
        val mime: String,
        val file: File,
        var output: java.io.FileOutputStream? = null,
        var size: Long = 0,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.blockNetworkLoads = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            addJavascriptInterface(FileBridge(), "TinyASR")
            webViewClient = LocalPageClient(
                WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this@MainActivity))
                    .build(),
            )
            webChromeClient = AppChromeClient()
        }
        setContentView(webView)
        webView.loadUrl("$APP_ORIGIN/assets/web/index.html?android=1")
    }

    override fun onDestroy() {
        permissionRequest?.deny()
        permissionRequest = null
        stagedFiles.values.forEach { it.output?.close(); it.file.delete() }
        stagedFiles.clear()
        pendingSave?.file?.delete()
        pendingSave = null
        filePicker?.onReceiveValue(null)
        filePicker = null
        webView.removeJavascriptInterface("TinyASR")
        webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FILE_PICKER_REQUEST) {
            val result = if (resultCode == RESULT_OK) {
                data?.let { intent ->
                    intent.clipData?.let { clip ->
                        Array(clip.itemCount) { index -> clip.getItemAt(index).uri }
                    } ?: intent.data?.let { arrayOf(it) }
                }
            } else null
            filePicker?.onReceiveValue(result)
            filePicker = null
        } else if (requestCode == SAVE_FILE_REQUEST) {
            val save = pendingSave
            pendingSave = null
            val target = if (resultCode == RESULT_OK) data?.data else null
            if (save == null || target == null) {
                save?.file?.delete()
                return
            }
            Thread {
                val error = runCatching {
                    contentResolver.openOutputStream(target)?.use { output ->
                        save.file.inputStream().use { input -> input.copyTo(output) }
                    } ?: error("Could not open the chosen file")
                }.exceptionOrNull()
                save.file.delete()
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (error == null) "فایل ذخیره شد" else "ذخیرهٔ فایل انجام نشد",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }.start()
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MICROPHONE_PERMISSION_REQUEST) {
            val request = permissionRequest
            permissionRequest = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                request?.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                request?.deny()
            }
        }
    }

    private inner class LocalPageClient(
        private val assetLoader: WebViewAssetLoader,
    ) : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
            assetLoader.shouldInterceptRequest(request.url)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.url.host != APP_HOST
    }

    private inner class AppChromeClient : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) {
            runOnUiThread {
                if (request.origin.host != APP_HOST ||
                    request.resources.toSet() != setOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                ) {
                    request.deny()
                } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else if (permissionRequest == null) {
                    permissionRequest = request
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_PERMISSION_REQUEST)
                } else {
                    request.deny()
                }
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            if (permissionRequest === request) permissionRequest = null
        }

        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams,
        ): Boolean {
            filePicker?.onReceiveValue(null)
            filePicker = callback
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
            }
            return try {
                startActivityForResult(intent, FILE_PICKER_REQUEST)
                true
            } catch (_: android.content.ActivityNotFoundException) {
                filePicker = null
                callback.onReceiveValue(null)
                false
            }
        }
    }

    private inner class FileBridge {
        @JavascriptInterface
        fun beginFile(name: String, mime: String): String? {
            if (!validExport(name, mime)) return null
            val id = UUID.randomUUID().toString()
            return synchronized(stagedFiles) {
                if (pendingSave != null || stagedFiles.isNotEmpty()) return@synchronized null
                runCatching {
                    val file = File.createTempFile("tinyasr-", ".export", cacheDir)
                    val save = PendingSave(name, mime, file, file.outputStream())
                    stagedFiles[id] = save
                    id
                }.getOrNull()
            }
        }

        @JavascriptInterface
        fun appendFile(id: String, chunk: String): Boolean = synchronized(stagedFiles) {
            val save = stagedFiles[id] ?: return false
            runCatching {
                require(chunk.length <= MAX_ENCODED_CHUNK)
                val data = Base64.decode(chunk, Base64.DEFAULT)
                require(save.size + data.size <= MAX_EXPORT_BYTES)
                save.output?.write(data) ?: error("Export is closed")
                save.size += data.size
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface
        fun finishFile(id: String) {
            val save = synchronized(stagedFiles) { stagedFiles.remove(id) } ?: return
            save.output?.close()
            runOnUiThread {
                pendingSave = save
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = save.mime.substringBefore(';')
                    putExtra(Intent.EXTRA_TITLE, save.name)
                }
                try {
                    startActivityForResult(intent, SAVE_FILE_REQUEST)
                } catch (_: android.content.ActivityNotFoundException) {
                    pendingSave = null
                    save.file.delete()
                    Toast.makeText(this@MainActivity, "ذخیرهٔ فایل در دسترس نیست", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun cancelFile(id: String) {
            synchronized(stagedFiles) { stagedFiles.remove(id) }?.let {
                it.output?.close()
                it.file.delete()
            }
        }
    }

    private fun validExport(name: String, mime: String): Boolean {
        val safeName = name.substringAfterLast('/').substringAfterLast('\\')
        val ext = safeName.substringAfterLast('.', "").lowercase()
        val allowed = mapOf(
            "txt" to "text/plain",
            "srt" to "application/x-subrip",
            "vtt" to "text/vtt",
            "lrc" to "text/plain",
            "wav" to "audio/wav",
        )
        return name == safeName && safeName.length <= 100 && allowed[ext] == mime.substringBefore(';')
    }

    companion object {
        private const val APP_HOST = "appassets.androidplatform.net"
        private const val APP_ORIGIN = "https://$APP_HOST"
        private const val FILE_PICKER_REQUEST = 100
        private const val SAVE_FILE_REQUEST = 101
        private const val MICROPHONE_PERMISSION_REQUEST = 102
        private const val MAX_ENCODED_CHUNK = 128 * 1024
        private const val MAX_EXPORT_BYTES = 512L * 1024 * 1024
    }
}
