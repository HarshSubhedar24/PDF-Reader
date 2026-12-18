package com.personal.pdfreader

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.pdf.PdfDocument
import androidx.pdf.viewer.fragment.PdfViewerFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private var titleLookup: Job? = null

    private val viewer: PdfReaderFragment?
        get() = supportFragmentManager.findFragmentById(R.id.pdf_container) as? PdfReaderFragment

    private val readerBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val currentViewer = checkNotNull(viewer)
            if (currentViewer.isTextSearchActive) {
                currentViewer.isTextSearchActive = false
            } else {
                showHome(currentViewer)
            }
        }
    }

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                result.data?.let(::openPdf)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.reader_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        onBackPressedDispatcher.addCallback(this, readerBack)
        showReader(viewer != null)
        viewer?.documentUri?.let(::showDocumentTitle)
        findViewById<Button>(R.id.open_pdf).setOnClickListener { launchPicker() }
        findViewById<Button>(R.id.scan_pdf).setOnClickListener {
            startActivity(Intent(this, ScanActivity::class.java))
        }
        findViewById<Button>(R.id.reader_document_title).setOnClickListener { launchPicker() }
        findViewById<View>(R.id.share_pdf).setOnClickListener { sharePdf() }
        findViewById<View>(R.id.edit_pdf).setOnClickListener { openEditingTools() }
        findViewById<View>(R.id.reader_home).setOnClickListener { viewer?.let(::showHome) }
        findViewById<Button>(R.id.search_pdf).setOnClickListener {
            val currentViewer = viewer ?: return@setOnClickListener
            currentViewer.isTextSearchActive = true
            if (!currentViewer.isTextSearchActive) {
                Toast.makeText(this, R.string.search_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        if (savedInstanceState == null) {
            handleViewIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    private fun handleViewIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) {
            openPdf(intent)
        }
    }

    private fun launchPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            openDocument.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun showReader(open: Boolean) {
        findViewById<View>(R.id.home_screen).visibility = if (open) View.GONE else View.VISIBLE
        findViewById<View>(R.id.reader_screen).visibility = if (open) View.VISIBLE else View.GONE
        readerBack.isEnabled = open
        setDocumentActionsVisible(false)
    }

    private fun showHome(currentViewer: PdfReaderFragment) {
        titleLookup?.cancel()
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .remove(currentViewer)
            .commitNow()
        showReader(false)
    }

    internal fun setDocumentActionsVisible(visible: Boolean) {
        val visibility = if (visible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.search_pdf).visibility = visibility
        findViewById<View>(R.id.share_pdf).visibility = visibility
        findViewById<View>(R.id.edit_pdf).visibility = visibility
    }

    private fun openEditingTools() {
        val uri = viewer?.documentUri ?: return
        val name = findViewById<Button>(R.id.reader_document_title).text.toString()
        val tools = arrayOf(
            getString(R.string.edit_annotations),
            getString(R.string.fill_pdf_forms),
            getString(R.string.manage_pages)
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.edit_pdf)
            .setItems(tools) { _, choice ->
                if (choice != 2 && !supportsPdfInk()) {
                    Toast.makeText(this, R.string.edit_extension_required, Toast.LENGTH_LONG).show()
                } else {
                    val destination = if (choice == 2) PageManagerActivity::class.java else EditPdfActivity::class.java
                    startActivity(Intent(this, destination).setData(uri).putExtra(Intent.EXTRA_TITLE, name)
                        .putExtra(EditPdfActivity.FILL_FORMS, choice == 1))
                }
            }
            .show()
    }

    private fun showDocumentTitle(uri: Uri) {
        titleLookup?.cancel()
        val title = findViewById<Button>(R.id.reader_document_title)
        val fallback = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.endsWith(".pdf", ignoreCase = true) }
            ?: getString(R.string.pdf_document)
        title.text = fallback
        title.tooltipText = fallback

        titleLookup = lifecycleScope.launch {
            val displayName = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor ->
                            val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameColumn >= 0 && cursor.moveToFirst()) cursor.getString(nameColumn) else null
                        }
                }.getOrNull()
            }
            val filename = displayName?.takeIf { it.isNotBlank() } ?: fallback
            title.text = filename
            title.tooltipText = filename
        }
    }

    private fun sharePdf() {
        val uri = viewer?.documentUri ?: return
        try {
            shareReadOnly(uri, "application/pdf")
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.share_unavailable, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.share_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun openPdf(intent: Intent) {
        val uri = intent.data
        if (uri?.scheme != ContentResolver.SCHEME_CONTENT) {
            Toast.makeText(this, R.string.unreadable_file, Toast.LENGTH_LONG).show()
            return
        }

        val readGrant = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val persistableReadGrant = readGrant or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        if ((intent.flags and persistableReadGrant) == persistableReadGrant) {
            try {
                contentResolver.takePersistableUriPermission(uri, readGrant)
            } catch (_: SecurityException) {
                // The provider can still allow reading with a temporary grant.
            }
        }

        val newViewer = PdfReaderFragment()
        showReader(true)
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.pdf_container, newViewer)
            .commitNow()
        newViewer.documentUri = uri
        showDocumentTitle(uri)
    }
}

internal fun android.content.Context.shareReadOnly(uri: Uri, mimeType: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(send, null))
}

class PdfReaderFragment : PdfViewerFragment() {
    override fun onLoadDocumentSuccess(document: PdfDocument) {
        (activity as? MainActivity)?.setDocumentActionsVisible(true)
    }

    override fun onLoadDocumentError(error: Throwable) {
        (activity as? MainActivity)?.setDocumentActionsVisible(false)
    }
}
