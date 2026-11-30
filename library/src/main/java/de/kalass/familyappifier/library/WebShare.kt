package de.kalass.familyappifier.library

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets a page hand content to other apps through the system share sheet.
 *
 * Android's WebView does not implement the Web Share API: unlike Chrome on Android it
 * has no `navigator.share` at all, and no setting turns one on. Pages detect its
 * absence and disable their share button, so [PAGE_SCRIPT] defines `navigator.share`
 * and `navigator.canShare` itself and forwards what they are given to an `ACTION_SEND`
 * intent. The usual chooser then appears, and the device's own rules - Family Link
 * policies, app time limits - decide which apps are actually offered, just as they do
 * for links that leave the app.
 *
 * Shared files cannot be passed through the bridge as they are, which only carries
 * strings, and the receiving app cannot read this app's files anyway. So the page
 * sends their content over in chunks, the app buffers them in its cache and hands out
 * `content:` addresses through a [FileProvider] that the chooser grants read access to.
 */
class WebShare(
    private val activity: AppCompatActivity,
    private val webView: WebView
) {
    /** Shares whose files the page is still handing over */
    private val shares = ConcurrentHashMap<String, Share>()
    private val directory = File(activity.cacheDir, SHARED)

    init {
        webView.addJavascriptInterface(Bridge(), BRIDGE)
        // The apps that received earlier shares have long read their files, and nothing
        // else ever cleans these up. Only what is there now is removed, so that a share
        // started in the meantime keeps its files.
        val leftovers = directory.listFiles()?.toList() ?: emptyList()
        if (leftovers.isNotEmpty()) {
            Thread { leftovers.forEach { it.deleteRecursively() } }.start()
        }
    }

    /**
     * Gives up the shares whose files are still being handed over. Those will never be
     * sent now, and a share already on its way to the chooser is no longer listed here.
     */
    fun discardPending() {
        shares.keys.toList().forEach { shares.remove(it)?.discard() }
    }

    /** The files of one share, while the page is still handing them over */
    private inner class Share(id: String) {
        private val root = File(directory, id)
        private val files = mutableListOf<Shared>()

        /** Opens the next file of this share and returns its index */
        fun add(name: String, declaredType: String): Int {
            val type = shareMimeType(name, declaredType)
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
            val fileName = safeFileName(
                name.ifEmpty { "shared" + (extension?.let { ".$it" } ?: "") }
            )
            // Every file in a folder of its own, so that two files of the same name both
            // keep the name the page gave them - that is what the receiving app shows
            val folder = File(root, files.size.toString())
            folder.mkdirs()
            if (!folder.isDirectory) throw IOException("Cannot store $fileName")
            val file = File(folder, fileName)
            files += Shared(file, type, FileOutputStream(file))
            return files.size - 1
        }

        fun write(index: Int, bytes: ByteArray) {
            val shared = files.getOrNull(index) ?: throw IOException("Unknown file $index")
            shared.output.write(bytes)
        }

        /** Closes the files and returns addresses the receiving app may read them at */
        fun seal(): Transfer {
            val uris = files.map {
                it.output.close()
                FileProvider.getUriForFile(activity, "${activity.packageName}$AUTHORITY", it.file)
            }
            return Transfer(uris, commonMimeType(files.map { it.mimeType }))
        }

        fun discard() {
            files.forEach { runCatching { it.output.close() } }
            root.deleteRecursively()
        }
    }

    private class Shared(val file: File, val mimeType: String, val output: OutputStream)

    /** The sealed files of a share, as the intent carries them */
    private class Transfer(val uris: List<Uri>, val mimeType: String)

    /** Receives the shares of [PAGE_SCRIPT], on a background thread */
    private inner class Bridge {
        @JavascriptInterface
        fun begin(): String = UUID.randomUUID().toString().also { shares[it] = Share(it) }

        /** Opens the next file of a share, or reports -1 if it cannot be buffered */
        @JavascriptInterface
        fun file(id: String, name: String, mimeType: String): Int {
            val share = shares[id] ?: return -1
            return try {
                share.add(name, mimeType)
            } catch (e: Exception) {
                -1
            }
        }

        @JavascriptInterface
        fun write(id: String, index: Int, base64: String): Boolean {
            val share = shares[id] ?: return false
            return try {
                share.write(index, Base64.decode(base64, Base64.DEFAULT))
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun send(id: String, title: String, text: String, url: String) {
            // Taken off the list first: from here on the share is on its way, and its
            // files have to outlive it so that the app it goes to can read them
            val share = shares.remove(id) ?: return
            activity.runOnUiThread { show(id, share, title, text, url) }
        }

        /** The page could not hand over its files, and has already reported that itself */
        @JavascriptInterface
        fun cancel(id: String) {
            shares.remove(id)?.discard()
        }
    }

    /** Offers the share to the system, which asks the user which app should take it */
    private fun show(id: String, share: Share, title: String, text: String, url: String) {
        val transfer = try {
            share.seal()
        } catch (e: Exception) {
            share.discard()
            failed(id, "Sharing failed: ${e.message}")
            return
        }
        val uris = transfer.uris
        val body = listOf(text, url).filter { it.isNotEmpty() }.joinToString("\n")
        val intent = Intent(
            if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND
        ).apply {
            type = if (uris.isEmpty()) "text/plain" else transfer.mimeType
            if (title.isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, title)
            if (body.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, body)
            when (uris.size) {
                0 -> Unit
                1 -> putExtra(Intent.EXTRA_STREAM, uris[0])
                else -> putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
            if (uris.isNotEmpty()) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // Without this the read permission only covers the intent's own data,
                // and the receiving app cannot open what EXTRA_STREAM points at
                clipData = ClipData("", arrayOf(transfer.mimeType), ClipData.Item(uris[0])).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
            }
        }
        try {
            // The chooser reports neither which app was picked nor whether the sheet was
            // dismissed, so the page is told the share went through once the sheet is up
            activity.startActivity(Intent.createChooser(intent, null))
            settle(id, null, null)
        } catch (e: Exception) {
            share.discard()
            failed(id, "No app available to share this")
        }
    }

    private fun failed(id: String, message: String) {
        // A page that swallows the rejection would leave the share silently doing
        // nothing, so the reason is shown either way
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
        settle(id, "AbortError", message)
    }

    /** Resolves or rejects the promise that [PAGE_SCRIPT] handed out for this share */
    private fun settle(id: String, error: String?, message: String?) {
        val arguments = listOf(id, error, message)
            .joinToString(", ") { if (it == null) "null" else JSONObject.quote(it) }
        webView.evaluateJavascript("$HELPER && $HELPER.settle($arguments)", null)
    }

    companion object {
        private const val BRIDGE = "FamilyAppifierShare"
        private const val HELPER = "window.__familyAppifierShare"
        private const val SHARED = "shared"

        /** Appended to the application id, see the provider in the library's manifest */
        private const val AUTHORITY = ".familyappifier.shares"

        /**
         * Gives a page the `navigator.share` and `navigator.canShare` that the WebView
         * does not have. It has to run before the page's own scripts look for them, and
         * may run any number of times.
         */
        const val PAGE_SCRIPT = """
(function () {
  // Nothing to do where the real thing exists, and nothing to do twice
  if (navigator.share) return;
  var bridge = window.${BRIDGE};
  if (!bridge) return;
  var CHUNK = 1024 * 1024;
  var pending = Object.create(null);

  // A DOMException is what the specification promises, so that a page can tell an
  // aborted share from a broken one
  function failure(name, message) {
    try {
      return new DOMException(message, name);
    } catch (e) {
      var error = new Error(message);
      error.name = name;
      return error;
    }
  }

  function filesOf(data) {
    return data.files ? Array.prototype.slice.call(data.files) : [];
  }

  // Whether there is anything the share sheet could carry, as canShare() reports it
  function shareable(data) {
    if (!data || typeof data !== 'object') return false;
    var anything = false;
    if ('files' in data) {
      var files = filesOf(data);
      if (!files.length) return false;
      for (var i = 0; i < files.length; i++) {
        // A File is a Blob, so this covers both
        if (!(files[i] instanceof Blob)) return false;
      }
      anything = true;
    }
    if (data.url) {
      try {
        new URL(data.url, location.href);
      } catch (e) {
        return false;
      }
      anything = true;
    }
    return anything || !!(data.title || data.text);
  }

  // Hands one file to the app in chunks, since the bridge only carries strings
  function hand(id, file) {
    var index = bridge.file(id, file.name || '', file.type || '');
    if (index < 0) return Promise.reject(new Error('cannot be stored for sharing'));
    var offset = 0;
    return new Promise(function (resolve, reject) {
      (function next() {
        if (offset >= file.size) return resolve();
        var reader = new FileReader();
        reader.onload = function () {
          var encoded = reader.result;
          offset += CHUNK;
          if (bridge.write(id, index, encoded.substring(encoded.indexOf(',') + 1))) next();
          else reject(new Error('cannot be stored for sharing'));
        };
        reader.onerror = function () {
          reject(reader.error || new Error('cannot be read'));
        };
        reader.readAsDataURL(file.slice(offset, offset + CHUNK));
      })();
    });
  }

  ${HELPER} = {
    settle: function (id, name, message) {
      var promise = pending[id];
      if (!promise) return;
      delete pending[id];
      if (name) promise.reject(failure(name, message));
      else promise.resolve();
    }
  };

  navigator.canShare = function (data) {
    return shareable(data);
  };

  navigator.share = function (data) {
    // The specification asks for a TypeError when there is nothing to share, and
    // reserves promise rejections for shares that were started and then failed
    if (!shareable(data)) return Promise.reject(new TypeError('There is nothing to share'));
    return new Promise(function (resolve, reject) {
      var id = bridge.begin();
      // One file after the other, so that at most one chunk is in memory at a time
      var handed = Promise.resolve();
      filesOf(data).forEach(function (file) {
        handed = handed.then(function () { return hand(id, file); });
      });
      handed.then(function () {
        pending[id] = { resolve: resolve, reject: reject };
        bridge.send(
          id,
          data.title || '',
          data.text || '',
          data.url ? new URL(data.url, location.href).href : ''
        );
      }).catch(function (error) {
        bridge.cancel(id);
        reject(failure('AbortError', String((error && error.message) || error)));
      });
    });
  };
})();
"""
    }
}

/**
 * The type decides which apps the chooser offers, and a page knows what it is sharing
 * better than the file name does - unlike a download, where the name comes from a
 * server that often just says application/octet-stream.
 */
private fun shareMimeType(name: String, declared: String): String =
    declared.substringBefore(';').trim().lowercase().ifEmpty { null }
        ?: MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

/**
 * One type for a whole share, as an intent only carries one. It stays as specific as
 * the files allow, so that the chooser keeps offering the apps that fit them.
 */
private fun commonMimeType(types: List<String>): String {
    val distinct = types.distinct()
    distinct.singleOrNull()?.let { return it }
    val groups = distinct.map { it.substringBefore('/') }.distinct()
    return groups.singleOrNull()?.let { "$it/*" } ?: "*/*"
}
