package com.personal.pdfreader

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.PdfDocument
import androidx.pdf.PdfWriteHandle
import androidx.pdf.ink.EditablePdfViewerFragment
import androidx.pdf.view.PdfView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal fun supportsPdfInk(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 18

internal fun View.padForSystemBars() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        insets
    }
    ViewCompat.requestApplyInsets(this)
}

internal fun editedPdfName(name: String, suffix: String): String =
    name.replace(Regex("(?i)\\.pdf$"), "").ifBlank { "Document" } + " - " + suffix + ".pdf"

internal fun writePdfCopy(context: Context, source: File, destination: Uri) {
    val sink = context.contentResolver.openOutputStream(destination, "wt")
        ?: throw IOException("The selected destination could not be opened")
    sink.use { output -> source.inputStream().use { it.copyTo(output) } }
}

@SuppressLint("NewApi")
@OptIn(ExperimentalPdfApi::class)
class EditPdfActivity : AppCompatActivity() {
    companion object {
        internal const val FILL_FORMS = "fill_pdf_forms"
    }

    private val edits by lazy { ViewModelProvider(this)[AnnotationExport::class.java] }
    private val editor: StillreadInkFragment?
        get() = supportFragmentManager.findFragmentById(R.id.editor_pdf_container) as? StillreadInkFragment
    private var loaded = false
    private lateinit var filename: String

    private val destination = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null && uri != intent.data) {
            edits.export(applicationContext, uri)
        } else if (uri != null) {
            Toast.makeText(this, R.string.pdf_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null || !supportsPdfInk()) {
            finish()
            return
        }
        setContentView(R.layout.activity_edit_pdf)
        findViewById<View>(R.id.editor_root).padForSystemBars()
        filename = intent.getStringExtra(Intent.EXTRA_TITLE) ?: getString(R.string.pdf_document)
        val title = if (intent.getBooleanExtra(FILL_FORMS, false)) R.string.fill_pdf_forms else R.string.edit_annotations
        findViewById<android.widget.TextView>(R.id.editor_title).setText(title)
        findViewById<Button>(R.id.editor_save).setOnClickListener { saveCopy() }
        findViewById<Button>(R.id.editor_cancel).setOnClickListener { confirmExit() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmExit()
        })
        if (editor == null) {
            val fragment = StillreadInkFragment()
            supportFragmentManager.beginTransaction()
                .replace(R.id.editor_pdf_container, fragment).commitNow()
            fragment.documentUri = uri
        }
        lifecycleScope.launch {
            edits.state.collect { state ->
                if (state == ExportState.Staged && edits.showPicker) {
                    edits.showPicker = false
                    chooseDestination()
                }
                if (state == ExportState.Saved) {
                    Toast.makeText(this@EditPdfActivity, R.string.pdf_saved, Toast.LENGTH_SHORT).show()
                    finish()
                }
                refreshButtons()
            }
        }
    }

    internal fun documentLoaded() {
        loaded = true
        val fragment = editor ?: return
        if (edits.state.value == ExportState.Idle && !fragment.isEditModeEnabled &&
            !intent.getBooleanExtra(FILL_FORMS, false)
        ) {
            fragment.isEditModeEnabled = true
        }
        refreshButtons()
    }

    internal fun editsApplied(handle: PdfWriteHandle) {
        edits.stage(applicationContext, handle)
    }

    internal fun applyFailed() {
        edits.state.value = ExportState.Idle
        Toast.makeText(this, R.string.pdf_edit_failed, Toast.LENGTH_LONG).show()
    }

    private fun refreshButtons() {
        val busy = edits.state.value == ExportState.Busy
        findViewById<Button>(R.id.editor_save).isEnabled = loaded && !busy
        findViewById<Button>(R.id.editor_cancel).isEnabled = !busy
        findViewById<View>(R.id.editor_progress).visibility = if (busy) View.VISIBLE else View.GONE
        if (edits.state.value == ExportState.Staged) {
            editor?.isEditModeEnabled = false
        }
        if (edits.error) {
            edits.error = false
            Toast.makeText(this, R.string.pdf_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveCopy() {
        if (edits.state.value == ExportState.Staged) {
            chooseDestination()
            return
        }
        if (edits.state.value != ExportState.Idle) return
        val fragment = editor ?: return
        if (!fragment.hasUnsavedChanges && !edits.stageAttempted) {
            Toast.makeText(this, R.string.no_pdf_edits, Toast.LENGTH_SHORT).show()
            return
        }
        edits.state.value = ExportState.Busy
        try {
            fragment.applyDraftEdits()
        } catch (_: Exception) {
            applyFailed()
        }
    }

    private fun chooseDestination() {
        destination.launch(editedPdfName(filename, getString(R.string.edited_suffix)))
    }

    private fun confirmExit() {
        if (edits.state.value == ExportState.Busy) return
        if (editor?.hasUnsavedChanges == true || edits.state.value == ExportState.Staged) {
            AlertDialog.Builder(this)
                .setMessage(R.string.unsaved_edits)
                .setPositiveButton(R.string.save_pdf_as) { _, _ -> saveCopy() }
                .setNegativeButton(R.string.discard_edits) { _, _ -> finish() }
                .setNeutralButton(R.string.cancel_editing, null)
                .show()
        } else {
            finish()
        }
    }
}

@SuppressLint("NewApi")
@OptIn(ExperimentalPdfApi::class)
class StillreadInkFragment : EditablePdfViewerFragment() {
    private val fillingForms: Boolean
        get() = activity?.intent?.getBooleanExtra(EditPdfActivity.FILL_FORMS, false) == true

    override fun onPdfViewCreated(pdfView: PdfView) {
        super.onPdfViewCreated(pdfView)
        pdfView.isFormFillingEnabled = fillingForms
    }

    override fun onRequestImmersiveMode(enterImmersive: Boolean) {
        if (fillingForms) isToolboxVisible = false
        else super.onRequestImmersiveMode(enterImmersive)
    }

    override fun onLoadDocumentSuccess(document: PdfDocument) {
        (activity as? EditPdfActivity)?.documentLoaded()
    }

    override fun onApplyEditsSuccess(handle: PdfWriteHandle) {
        (activity as? EditPdfActivity)?.editsApplied(handle) ?: handle.close()
    }

    override fun onApplyEditsFailed(error: Throwable) {
        (activity as? EditPdfActivity)?.applyFailed()
    }
}

internal enum class ExportState { Idle, Busy, Staged, Saved }

class AnnotationExport : ViewModel() {
    internal val state = MutableStateFlow(ExportState.Idle)
    internal var showPicker = false
    internal var stageAttempted = false
    internal var error = false
    private var stagedFile: File? = null

    internal fun stage(context: Context, handle: PdfWriteHandle) {
        stageAttempted = true
        viewModelScope.launch {
            stagedFile = withContext(Dispatchers.IO) {
                var file: File? = null
                try {
                    handle.use {
                        file = File.createTempFile("stillread-ink-", ".pdf", context.cacheDir)
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { handle.writeTo(it) }
                    }
                    PdfPageFiles.validate(context, checkNotNull(file))
                    file
                } catch (e: kotlinx.coroutines.CancellationException) {
                    file?.delete()
                    throw e
                } catch (_: Exception) {
                    file?.delete()
                    null
                }
            }
            error = stagedFile == null
            showPicker = !error
            state.value = if (error) ExportState.Idle else ExportState.Staged
        }
    }

    internal fun export(context: Context, uri: Uri) {
        val file = stagedFile ?: return
        if (state.value != ExportState.Staged) return
        state.value = ExportState.Busy
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { writePdfCopy(context, file, uri) }.isSuccess
            }
            error = !saved
            state.value = if (saved) ExportState.Saved else ExportState.Staged
        }
    }

    override fun onCleared() {
        stagedFile?.delete()
    }
}
