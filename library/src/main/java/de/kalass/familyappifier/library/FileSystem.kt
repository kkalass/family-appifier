package de.kalass.familyappifier.library

import android.app.Activity
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Lets a page write files into a folder the user picks - the part of the File System
 * Access API that an export needs.
 *
 * The WebView does have a `showDirectoryPicker`, but it opens nothing: the call never
 * settles, so a page's "choose a folder" button simply does nothing at all. There is no
 * setting that turns a working one on, so [PAGE_SCRIPT] replaces it, along with the
 * handles it hands out, and the app answers with Android's own document picker
 * (`ACTION_OPEN_DOCUMENT_TREE`). What the page then writes goes through the Storage
 * Access Framework into the folder the user chose - which may be on an SD card or in
 * another app's space, places this app cannot reach by itself.
 *
 * Only what writing an export needs is provided: folders and files are looked up and
 * created, and a file is written from its start to its end. Reading a file back,
 * listing a folder and writing at a position are not - a page that asks for those is
 * told so, rather than being left waiting like the WebView's own picker leaves it.
 *
 * Every call answers through [settle] rather than returning, because a bridge method
 * blocks the page's script while it runs: writing a few hundred photographs that way
 * would freeze everything the page draws, progress included.
 */
class FileSystem(
    private val activity: AppCompatActivity,
    private val webView: WebView
) {

    private val resolver = activity.contentResolver
    private val executor = Executors.newCachedThreadPool()

    /** The folders and files the page holds handles to, by the id it knows them under */
    private val nodes = ConcurrentHashMap<String, Node>()

    /** One handle per document, so that a page asking twice gets the same one back */
    private val known = ConcurrentHashMap<String, Node>()

    private val writers = ConcurrentHashMap<String, Writer>()

    /** The call waiting for the folder dialog; only one dialog can be open */
    @Volatile
    private var picking: String? = null

    private val folderDialog = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val call = picking ?: return@registerForActivityResult
        picking = null
        val tree = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || tree == null) {
            // Closing the dialog is how the API says "no folder", and pages expect it
            fail(call, "AbortError", "No folder was chosen")
        } else {
            answer(call) { root(tree).describe() }
        }
    }

    init {
        webView.addJavascriptInterface(Bridge(), BRIDGE)
    }

    /** Lets go of what is still open; the folder itself keeps whatever was written */
    fun release() {
        writers.keys.toList().forEach { writers.remove(it)?.discard() }
        nodes.clear()
        known.clear()
        executor.shutdownNow()
    }

    /** A folder or a file in it, as the page holds it */
    private inner class Node(
        val tree: Uri,
        val documentId: String,
        val name: String,
        val directory: Boolean,
        /** Whether this app made it; only then may giving up a write take it away again */
        val fresh: Boolean,
        val parent: Node?
    ) {
        val id: String = UUID.randomUUID().toString()
        val uri: Uri get() = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)

        /**
         * What lies in this folder, by name. Read once: asking the picker's provider for
         * every single name would cost a full listing each time, and an export writing a
         * few hundred files would spend longer listing than writing. A folder someone
         * changes elsewhere while the page writes is therefore not noticed.
         */
        private var children: MutableMap<String, Node>? = null

        @Synchronized
        fun child(childName: String): Node? = listing()[childName]

        @Synchronized
        fun remember(child: Node) {
            listing()[child.name] = child
        }

        @Synchronized
        fun forget(childName: String) {
            listing().remove(childName)
        }

        private fun listing(): MutableMap<String, Node> = children ?: read().also { children = it }

        private fun read(): MutableMap<String, Node> {
            val found = LinkedHashMap<String, Node>()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childId = cursor.getString(0) ?: continue
                    val childName = cursor.getString(1) ?: continue
                    found[childName] = node(tree, childId, childName, isFolder(cursor.getString(2)), false, this)
                }
            }
            return found
        }

        /** Hands this out to the page, which from now on names it by its id */
        fun describe(): String {
            nodes[id] = this
            return JSONObject()
                .put("id", id)
                .put("name", name)
                .put("kind", if (directory) "directory" else "file")
                .toString()
        }
    }

    /** A file being written, from its start to its end */
    private inner class Writer(val node: Node, val output: OutputStream, val keepsWhatWasThere: Boolean) {
        fun finish() {
            output.close()
        }

        /** The page gave up on this file: what was written is of no use to anyone */
        fun discard() {
            runCatching { output.close() }
            if (node.fresh && !keepsWhatWasThere) {
                runCatching { DocumentsContract.deleteDocument(resolver, node.uri) }
                node.parent?.forget(node.name)
            }
        }
    }

    /** An answer the page is to get as a rejection, under the name the API gives it */
    private class Refusal(val error: String, message: String) : Exception(message)

    /** Receives the calls of [PAGE_SCRIPT]; each answers later, off the page's thread */
    private inner class Bridge {
        @JavascriptInterface
        fun pick(call: String) {
            activity.runOnUiThread {
                if (picking != null) {
                    fail(call, "InvalidStateError", "A folder is already being chosen")
                    return@runOnUiThread
                }
                picking = call
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                try {
                    folderDialog.launch(intent)
                    // The dialog is in front of the page now. A page that waits for a sign
                    // that something opened - because a WebView's own picker gives none -
                    // gets the one any other window taking the focus would give it.
                    evaluate("$HELPER.opened()")
                } catch (e: Exception) {
                    picking = null
                    fail(call, "NotAllowedError", "This device has no folder picker")
                }
            }
        }

        @JavascriptInterface
        fun directory(call: String, parentId: String, name: String, create: Boolean) {
            answer(call) { entry(parentId, name, create, directory = true).describe() }
        }

        @JavascriptInterface
        fun file(call: String, parentId: String, name: String, create: Boolean) {
            answer(call) { entry(parentId, name, create, directory = false).describe() }
        }

        @JavascriptInterface
        fun remove(call: String, parentId: String, name: String) {
            answer(call) {
                val parent = held(parentId)
                val child = parent.child(name) ?: throw Refusal("NotFoundError", "\"$name\" is not in this folder")
                if (!DocumentsContract.deleteDocument(resolver, child.uri)) {
                    throw Refusal("NoModificationAllowedError", "\"$name\" cannot be removed")
                }
                parent.forget(name)
                null
            }
        }

        @JavascriptInterface
        fun open(call: String, fileId: String, keepExistingData: Boolean) {
            answer(call) {
                val node = held(fileId)
                if (node.directory) throw Refusal("TypeMismatchError", "\"${node.name}\" is a folder")
                // "wt" empties the file first, which is what a writable does unless it was
                // asked to keep what is there. Not every provider offers it, and for a file
                // this app has just made there is nothing to empty anyway.
                val mode = if (keepExistingData) "w" else "wt"
                val stream = runCatching { resolver.openOutputStream(node.uri, mode) }
                    .getOrNull()
                    ?: resolver.openOutputStream(node.uri)
                    ?: throw Refusal("NotAllowedError", "\"${node.name}\" cannot be written")
                val id = UUID.randomUUID().toString()
                writers[id] = Writer(node, BufferedOutputStream(stream, BUFFER), keepExistingData)
                JSONObject.quote(id)
            }
        }

        @JavascriptInterface
        fun write(call: String, writerId: String, base64: String) {
            answer(call) {
                writing(writerId).output.write(Base64.decode(base64, Base64.DEFAULT))
                null
            }
        }

        @JavascriptInterface
        fun close(call: String, writerId: String) {
            answer(call) {
                val writer = writers.remove(writerId)
                    ?: throw Refusal("InvalidStateError", "This file is no longer open")
                try {
                    writer.finish()
                } catch (e: Exception) {
                    writer.discard()
                    throw e
                }
                null
            }
        }

        @JavascriptInterface
        fun abort(call: String, writerId: String) {
            answer(call) {
                writers.remove(writerId)?.discard()
                null
            }
        }

        private fun writing(writerId: String): Writer =
            writers[writerId] ?: throw Refusal("InvalidStateError", "This file is no longer open")
    }

    /** The folder the user chose, as the page's first handle */
    private fun root(tree: Uri): Node {
        val documentId = DocumentsContract.getTreeDocumentId(tree)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
        val name = column(uri, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "Ordner"
        return node(tree, documentId, name, directory = true, fresh = false, parent = null)
    }

    /** A folder's child of that name, made if it is not there and the page asked for it */
    private fun entry(parentId: String, name: String, create: Boolean, directory: Boolean): Node {
        val parent = held(parentId)
        if (!parent.directory) throw Refusal("TypeMismatchError", "\"${parent.name}\" is not a folder")
        parent.child(name)?.let { child ->
            if (child.directory != directory) {
                throw Refusal(
                    "TypeMismatchError",
                    if (directory) "\"$name\" is a file" else "\"$name\" is a folder"
                )
            }
            return child
        }
        if (!create) throw Refusal("NotFoundError", "\"$name\" is not in this folder")
        val type = if (directory) DocumentsContract.Document.MIME_TYPE_DIR else mimeTypeFor(name, null)
        val uri = runCatching { DocumentsContract.createDocument(resolver, parent.uri, type, name) }
            .getOrNull()
            ?: throw Refusal("NoModificationAllowedError", "\"$name\" cannot be created here")
        // The picker's provider has the last word on the name: it drops what a name may not
        // hold, and gives a second file of the same name a number. So the handle reports
        // the name the file actually got, not the one that was asked for.
        val made = node(
            parent.tree,
            DocumentsContract.getDocumentId(uri),
            column(uri, DocumentsContract.Document.COLUMN_DISPLAY_NAME) ?: name,
            directory,
            fresh = true,
            parent = parent
        )
        parent.remember(made)
        return made
    }

    private fun held(id: String): Node =
        nodes[id] ?: throw Refusal("NotFoundError", "This folder is no longer open")

    private fun node(
        tree: Uri,
        documentId: String,
        name: String,
        directory: Boolean,
        fresh: Boolean,
        parent: Node?
    ): Node = known.getOrPut("$tree\u0000$documentId") {
        Node(tree, documentId, name, directory, fresh, parent)
    }

    private fun column(uri: Uri, name: String): String? =
        resolver.query(uri, arrayOf(name), null, null, null)?.use { cursor: Cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    /** Runs a call's work away from the page and answers with what it returned, as JSON */
    private fun answer(call: String, work: () -> String?) {
        try {
            executor.execute {
                try {
                    settle(call, work())
                } catch (e: Exception) {
                    val refusal = e as? Refusal
                    fail(
                        call,
                        refusal?.error ?: if (outOfSpace(e)) "QuotaExceededError" else "InvalidStateError",
                        e.message ?: e.toString()
                    )
                }
            }
        } catch (e: Exception) {
            fail(call, "InvalidStateError", "The app is closing")
        }
    }

    private fun settle(call: String, value: String?) {
        evaluate("$HELPER.settle(${JSONObject.quote(call)}, null, null, ${value ?: "null"})")
    }

    private fun fail(call: String, error: String, message: String) {
        evaluate("$HELPER.settle(${JSONObject.quote(call)}, ${JSONObject.quote(error)}, ${JSONObject.quote(message)}, null)")
    }

    private fun evaluate(script: String) {
        activity.runOnUiThread {
            if (!activity.isDestroyed) webView.evaluateJavascript("$HELPER && $script", null)
        }
    }

    companion object {
        private const val BRIDGE = "FamilyAppifierFiles"
        private const val HELPER = "window.__familyAppifierFiles"
        private const val BUFFER = 64 * 1024

        private fun isFolder(mimeType: String?): Boolean = mimeType == DocumentsContract.Document.MIME_TYPE_DIR

        /** Whether a write failed because there is no room left on the device */
        private fun outOfSpace(error: Throwable?): Boolean {
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is ErrnoException && cause.errno == OsConstants.ENOSPC) return true
                if (cause is IOException && cause.message?.contains("ENOSPC") == true) return true
                cause = cause.cause
            }
            return false
        }

        /**
         * Gives a page a `showDirectoryPicker` that opens the device's folder dialog, and
         * the handles it hands out. It has to run before the page's own scripts ask
         * whether there is one, and may run any number of times.
         */
        const val PAGE_SCRIPT = """
(function () {
  var bridge = window.${BRIDGE};
  if (!bridge || ${HELPER}) return;
  // The WebView's own showDirectoryPicker is not left in place: it exists, and it opens
  // nothing - so a page that finds it offers a folder and then stands still.
  var CHUNK = 1024 * 1024;
  var calls = Object.create(null);
  var last = 0;

  // A DOMException is what the specification promises, so that a page can tell a closed
  // dialog or a full device from anything else that went wrong
  function failure(name, message) {
    try {
      return new DOMException(message, name);
    } catch (e) {
      var error = new Error(message);
      error.name = name;
      return error;
    }
  }

  // Every call is answered by the app through settle(), never by the bridge itself: a
  // bridge call holds up everything the page does until it returns
  function ask(send) {
    return new Promise(function (resolve, reject) {
      last += 1;
      var id = String(last);
      calls[id] = { resolve: resolve, reject: reject };
      try {
        send(id);
      } catch (e) {
        delete calls[id];
        reject(failure('InvalidStateError', String((e && e.message) || e)));
      }
    });
  }

  function named(name) {
    if (typeof name !== 'string' || name === '' || name === '.' || name === '..' || name.indexOf('/') >= 0) {
      throw new TypeError('Name is not allowed: ' + name);
    }
    return name;
  }

  function handle(about) {
    return about.kind === 'directory' ? folder(about) : file(about);
  }

  function entry(about, kind) {
    return {
      kind: kind,
      name: about.name,
      __id: about.id,
      isSameEntry: function (other) {
        return Promise.resolve(!!other && other.__id === about.id);
      },
      // The folder was chosen for this page a moment ago, and the choice is the grant
      queryPermission: function () { return Promise.resolve('granted'); },
      requestPermission: function () { return Promise.resolve('granted'); }
    };
  }

  function folder(about) {
    var self = entry(about, 'directory');
    self.getDirectoryHandle = function (name, options) {
      try { named(name); } catch (e) { return Promise.reject(e); }
      return ask(function (id) {
        bridge.directory(id, about.id, name, !!(options && options.create));
      }).then(folder);
    };
    self.getFileHandle = function (name, options) {
      try { named(name); } catch (e) { return Promise.reject(e); }
      return ask(function (id) {
        bridge.file(id, about.id, name, !!(options && options.create));
      }).then(file);
    };
    self.removeEntry = function (name) {
      try { named(name); } catch (e) { return Promise.reject(e); }
      return ask(function (id) { bridge.remove(id, about.id, name); });
    };
    self.resolve = function () { return Promise.resolve(null); };
    // Listing a folder is not provided, and saying so beats answering with nothing
    self.entries = self.values = self.keys = function () {
      throw failure('NotSupportedError', 'This app cannot list a folder');
    };
    return self;
  }

  function file(about) {
    var self = entry(about, 'file');
    self.createWritable = function (options) {
      return ask(function (id) {
        bridge.open(id, about.id, !!(options && options.keepExistingData));
      }).then(writable);
    };
    self.getFile = function () {
      return Promise.reject(failure('NotReadableError', 'This app cannot read a chosen file back'));
    };
    return self;
  }

  // The bridge only carries strings, so the bytes go over as base64, a piece at a time
  function encoded(bytes) {
    var binary = '';
    for (var i = 0; i < bytes.length; i += 0x8000) {
      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    }
    return btoa(binary);
  }

  function bytesOf(data) {
    if (typeof data === 'string') return new TextEncoder().encode(data);
    if (ArrayBuffer.isView(data)) return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
    if (data instanceof ArrayBuffer) return new Uint8Array(data);
    return null;
  }

  function writable(writerId) {
    var open = true;

    function hand(bytes) {
      var offset = 0;
      function next() {
        if (offset >= bytes.length) return Promise.resolve();
        var piece = bytes.subarray(offset, offset + CHUNK);
        offset += piece.length;
        return ask(function (id) { bridge.write(id, writerId, encoded(piece)); }).then(next);
      }
      return next();
    }

    return {
      write: function (data) {
        if (!open) return Promise.reject(failure('InvalidStateError', 'This file is closed'));
        if (data && typeof data === 'object' && typeof data.type === 'string' && !(data instanceof Blob)) {
          if (data.type !== 'write' || data.position != null) {
            return Promise.reject(failure('NotSupportedError', 'This app writes a file from its start to its end'));
          }
          data = data.data;
        }
        if (data instanceof Blob) {
          return data.arrayBuffer().then(function (buffer) { return hand(new Uint8Array(buffer)); });
        }
        var bytes = bytesOf(data);
        if (!bytes) return Promise.reject(new TypeError('This cannot be written to a file'));
        return bytes.length ? hand(bytes) : Promise.resolve();
      },
      seek: function () {
        return Promise.reject(failure('NotSupportedError', 'This app writes a file from its start to its end'));
      },
      truncate: function () {
        return Promise.reject(failure('NotSupportedError', 'This app writes a file from its start to its end'));
      },
      close: function () {
        if (!open) return Promise.resolve();
        open = false;
        return ask(function (id) { bridge.close(id, writerId); });
      },
      abort: function () {
        if (!open) return Promise.resolve();
        open = false;
        return ask(function (id) { bridge.abort(id, writerId); });
      }
    };
  }

  ${HELPER} = {
    settle: function (id, name, message, value) {
      var call = calls[id];
      if (!call) return;
      delete calls[id];
      if (name) call.reject(failure(name, message));
      else call.resolve(value);
    },
    opened: function () {
      try {
        window.dispatchEvent(new Event('blur'));
      } catch (e) {}
    }
  };

  var picker = function () {
    return ask(function (id) { bridge.pick(id); }).then(folder);
  };
  // The WebView's own one is in the way, and an assignment that it refuses says nothing
  try { window.showDirectoryPicker = picker; } catch (e) {}
  if (window.showDirectoryPicker !== picker) {
    Object.defineProperty(window, 'showDirectoryPicker', { value: picker, configurable: true, writable: true });
  }
})();
"""
    }
}
