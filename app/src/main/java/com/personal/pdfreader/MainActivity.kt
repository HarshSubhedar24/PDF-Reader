package com.personal.pdfreader

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.pdf.PdfDocument
import androidx.pdf.viewer.fragment.PdfViewerFragment

class MainActivity : AppCompatActivity() {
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
        findViewById<Button>(R.id.open_pdf).setOnClickListener { launchPicker() }
        findViewById<Button>(R.id.reader_open_pdf).setOnClickListener { launchPicker() }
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
        setSearchVisible(false)
    }

    private fun showHome(currentViewer: PdfReaderFragment) {
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .remove(currentViewer)
            .commitNow()
        showReader(false)
    }

    internal fun setSearchVisible(visible: Boolean) {
        findViewById<Button>(R.id.search_pdf).visibility = if (visible) View.VISIBLE else View.GONE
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
    }
}

class PdfReaderFragment : PdfViewerFragment() {
    override fun onLoadDocumentSuccess(document: PdfDocument) {
        (activity as? MainActivity)?.setSearchVisible(true)
    }

    override fun onLoadDocumentError(error: Throwable) {
        (activity as? MainActivity)?.setSearchVisible(false)
    }
}
