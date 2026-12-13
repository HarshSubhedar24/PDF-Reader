package com.personal.pdfreader

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class PageManagerActivity : AppCompatActivity() {
    private val model by lazy { ViewModelProvider(this)[PageManager::class.java] }
    private lateinit var list: RecyclerView
    private lateinit var controls: MaterialButton
    private lateinit var save: MaterialButton
    private lateinit var close: MaterialButton
    private lateinit var status: TextView
    private lateinit var filename: String
    private lateinit var adapter: PagesAdapter

    private val createCopy = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) {
        if (it != null && it != intent.data) model.save(it)
        else if (it != null) notify(R.string.pdf_save_failed)
    }
    private val mergeFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty()) model.prepare(model.pages.toList(), append = files, suffix = getString(R.string.merged_suffix))
    }
    private val splitFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        if (folder != null) model.split(folder, filename, getString(R.string.page_suffix))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val source = intent.data ?: run { finish(); return }
        filename = intent.getStringExtra(Intent.EXTRA_TITLE) ?: getString(R.string.pdf_document)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            padForSystemBars()
        }
        val toolbar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        close = button(R.string.cancel_editing, ::confirmExit)
        controls = button(R.string.page_actions, ::chooseAction)
        save = button(R.string.save_pdf_as, ::saveCopy)
        toolbar.addView(close)
        toolbar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        toolbar.addView(controls)
        toolbar.addView(save)
        root.addView(toolbar)
        status = TextView(this).apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        root.addView(status)
        list = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@PageManagerActivity) }
        adapter = PagesAdapter()
        list.adapter = adapter
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled(): Boolean = model.state.value == ExportState.Idle
            override fun onMove(recyclerView: RecyclerView, source: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val from = source.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                model.move(from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                adapter.notifyDataSetChanged()
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
        }).attachToRecyclerView(list)
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmExit()
        })
        model.load(source)
        lifecycleScope.launch {
            model.state.collect { state ->
                val busy = state == ExportState.Busy
                close.isEnabled = !busy
                controls.isEnabled = state == ExportState.Idle && model.pages.isNotEmpty()
                save.isEnabled = !busy && model.pages.isNotEmpty()
                list.suppressLayout(busy)
                status.setText(if (busy) R.string.pdf_exporting else R.string.page_manager_hint)
                adapter.notifyDataSetChanged()
                model.error?.let(::notify)
                model.error = null
                if (model.pickOutput && state == ExportState.Staged) {
                    model.pickOutput = false
                    launchOutput()
                }
                if (state == ExportState.Saved) {
                    notify(R.string.pdf_saved)
                    finish()
                }
            }
        }
    }

    private fun chooseAction() {
        val selected = model.selectedPages()
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        fun action(label: Int, edit: () -> Unit) { actions.add(label to edit) }
        if (selected.isNotEmpty()) {
            listOf(90, 180, 270).zip(listOf(R.string.rotate_90, R.string.rotate_180, R.string.rotate_270))
                .forEach { (angle, label) -> action(label) { model.rotate(angle); adapter.notifyDataSetChanged() } }
            if (selected.size < model.pages.size) {
                action(R.string.delete_pages) {
                    AlertDialog.Builder(this).setMessage(R.string.confirm_delete_pages)
                        .setPositiveButton(R.string.delete_pages) { _, _ -> model.delete(); adapter.notifyDataSetChanged() }
                        .setNegativeButton(R.string.cancel_editing, null).show()
                }
            }
            action(R.string.extract_pages) { model.prepare(selected, extract = true, suffix = getString(R.string.extracted_suffix)) }
            if (selected.size == 1) {
                val page = selected.single()
                action(R.string.add_pdf_note) { editMarkup(page, true) }
                action(R.string.add_pdf_text_box) { editMarkup(page, false) }
                if (page.markups.isNotEmpty()) {
                    action(R.string.remove_new_markups) {
                        model.setMarkups(page.id, emptyList())
                        adapter.notifyDataSetChanged()
                    }
                }
                val index = model.pages.indexOf(page)
                if (index > 0) action(R.string.move_page_up) { model.move(index, index - 1); adapter.notifyDataSetChanged() }
                if (index < model.pages.lastIndex) action(R.string.move_page_down) { model.move(index, index + 1); adapter.notifyDataSetChanged() }
            }
        }
        action(R.string.insert_blank_page) { model.insert(); adapter.notifyDataSetChanged() }
        action(R.string.merge_pdfs) { mergeFiles.launch(arrayOf("application/pdf")) }
        action(R.string.split_pdf_pages) {
            model.splitPages = selected.ifEmpty { model.pages.toList() }
            splitFolder.launch(null)
        }
        AlertDialog.Builder(this).setTitle(R.string.page_actions)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, index -> actions[index].second() }
            .show()
    }

    private fun editMarkup(page: PageChange, isNote: Boolean) {
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(6), dp(24), dp(6))
        }
        val input = EditText(this).apply {
            setHint(if (isNote) R.string.annotation_note_hint else R.string.annotation_text_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            filters = arrayOf(android.text.InputFilter.LengthFilter(if (isNote) 400 else 80))
        }
        fields.addView(input)
        fun choices(label: Int, values: Array<String>): Spinner {
            fields.addView(TextView(this).apply { setText(label) })
            return Spinner(this).apply {
                adapter = ArrayAdapter(this@PageManagerActivity, android.R.layout.simple_spinner_dropdown_item, values)
                minimumHeight = dp(48)
                fields.addView(this)
            }
        }
        val position = choices(R.string.annotation_position, resources.getStringArray(R.array.annotation_positions))
        val color = choices(R.string.annotation_color, resources.getStringArray(R.array.annotation_colors))
        val opacity = choices(R.string.annotation_opacity, arrayOf("100%", "75%", "50%"))
        val size = if (isNote) null else choices(R.string.annotation_text_size, arrayOf("10 pt", "12 pt", "14 pt"))
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isNote) R.string.add_pdf_note else R.string.add_pdf_text_box)
            .setView(fields)
            .setPositiveButton(R.string.add_annotation, null)
            .setNegativeButton(R.string.cancel_editing, null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            if (!isNote && !PdfPageFiles.textBoxCanEncode(text.replace("\n", ""))) {
                input.error = getString(R.string.annotation_unsupported_letters)
                return@setOnClickListener
            }
            val markup = PageMarkup(text, isNote, position.selectedItemPosition, color.selectedItemPosition,
                listOf(10, 12, 14)[size?.selectedItemPosition ?: 0],
                listOf(1f, .75f, .5f)[opacity.selectedItemPosition])
            model.setMarkups(page.id, page.markups + markup)
            adapter.notifyDataSetChanged()
            dialog.dismiss()
        }
    }

    private fun saveCopy() {
        if (model.state.value == ExportState.Staged) launchOutput()
        else if (model.state.value == ExportState.Idle) {
            model.prepare(model.pages.toList(), suffix = getString(R.string.edited_suffix))
        }
    }

    private fun launchOutput() = createCopy.launch(editedPdfName(filename, model.outputSuffix))

    private fun confirmExit() {
        if (model.state.value == ExportState.Busy) return
        if (model.hasChanges || model.state.value == ExportState.Staged) {
            AlertDialog.Builder(this).setMessage(R.string.unsaved_edits)
                .setPositiveButton(R.string.save_pdf_as) { _, _ -> saveCopy() }
                .setNegativeButton(R.string.discard_edits) { _, _ -> finish() }
                .setNeutralButton(R.string.cancel_editing, null).show()
        } else finish()
    }

    private fun notify(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()
    private fun button(label: Int, action: () -> Unit) = MaterialButton(this).apply {
        setText(label)
        minimumHeight = dp(48)
        setOnClickListener { action() }
    }

    private inner class PagesAdapter : RecyclerView.Adapter<PageRow>() {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int): Long = model.pages[position].id.toLong()
        override fun getItemCount(): Int = model.pages.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageRow {
            val row = LinearLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            val image = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val check = CheckBox(parent.context)
            row.addView(image, LinearLayout.LayoutParams(dp(80), dp(96)))
            row.addView(check, LinearLayout.LayoutParams(0, -2, 1f))
            return PageRow(row, image, check)
        }

        override fun onBindViewHolder(holder: PageRow, position: Int) {
            val change = model.pages[position]
            holder.render?.cancel()
            holder.image.setImageDrawable(null)
            holder.image.rotation = change.rotation.toFloat()
            holder.check.setOnCheckedChangeListener(null)
            holder.check.isChecked = change.id in model.selection
            holder.check.isEnabled = model.state.value == ExportState.Idle
            holder.check.text = if (change.sourceIndex == null) {
                getString(R.string.blank_page_row, position + 1)
            } else getString(R.string.numbered_page_row, position + 1, change.sourceIndex + 1)
            if (change.markups.isNotEmpty()) {
                holder.check.append(getString(R.string.pending_markups, change.markups.size))
            }
            holder.check.setOnCheckedChangeListener { _, checked ->
                if (checked) model.selection.add(change.id) else model.selection.remove(change.id)
            }
            holder.render = lifecycleScope.launch { holder.image.setImageBitmap(model.thumbnail(change)) }
        }

        override fun onViewRecycled(holder: PageRow) {
            holder.render?.cancel()
            holder.image.setImageDrawable(null)
        }
    }

    private class PageRow(view: View, val image: ImageView, val check: CheckBox) : RecyclerView.ViewHolder(view) {
        var render: Job? = null
    }
}

class PageManager(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    internal val pages = mutableListOf<PageChange>()
    internal val selection = mutableSetOf<Int>()
    internal val state = MutableStateFlow(ExportState.Idle)
    internal var error: Int? = null
    internal var outputSuffix = ""
    internal var pickOutput = false
    internal var splitPages = emptyList<PageChange>()
    internal var hasChanges = false
        private set
    private var source: File? = null
    private var staged: File? = null
    private var nextId = 0
    private val thumbnails = LruCache<Int, android.graphics.Bitmap>(40)
    private val thumbnailIo = Dispatchers.IO.limitedParallelism(2)

    internal fun load(uri: Uri) {
        if (source != null || state.value == ExportState.Busy) return
        state.value = ExportState.Busy
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                var input: File? = null
                try {
                    input = PdfPageFiles.copyFrom(context, uri)
                    val count = PdfPageFiles.open(context, input).use {
                        if (it.isEncrypted || it.numberOfPages == 0) throw IOException("Unsupported PDF")
                        it.numberOfPages
                    }
                    input to count
                } catch (e: Exception) {
                    input?.delete()
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
            }
            if (loaded == null) error = R.string.pdf_edit_failed
            else {
                source = loaded.first
                pages.addAll(List(loaded.second) { PageChange(nextId++, it) })
            }
            state.value = ExportState.Idle
        }
    }

    internal suspend fun thumbnail(page: PageChange): android.graphics.Bitmap? {
        val original = source ?: return null
        val index = page.sourceIndex ?: return null
        return thumbnails.get(index) ?: withContext(thumbnailIo) {
            runCatching { PdfPageFiles.thumbnail(original, page) }.getOrNull()?.also { thumbnails.put(index, it) }
        }
    }

    internal fun selectedPages(): List<PageChange> = pages.filter { it.id in selection }
    internal fun move(from: Int, to: Int) {
        pages.add(to, pages.removeAt(from))
        hasChanges = true
    }

    internal fun insert() {
        val index = pages.indexOfLast { it.id in selection }
        pages.add(if (index < 0) pages.size else index + 1, PageChange(nextId++, null))
        hasChanges = true
    }

    internal fun setMarkups(id: Int, markups: List<PageMarkup>) {
        val index = pages.indexOfFirst { it.id == id }
        if (index >= 0) {
            pages[index] = pages[index].copy(markups = markups)
            hasChanges = true
        }
    }

    internal fun rotate(angle: Int) {
        pages.replaceAll { if (it.id in selection) it.copy(rotation = (it.rotation + angle) % 360) else it }
        hasChanges = true
    }

    internal fun delete() {
        if (selection.size >= pages.size) return
        pages.removeAll { it.id in selection }
        selection.clear()
        hasChanges = true
    }

    internal fun prepare(changes: List<PageChange>, extract: Boolean = false, append: List<Uri> = emptyList(), suffix: String) {
        val input = source ?: return
        if (state.value != ExportState.Idle || changes.isEmpty()) return
        state.value = ExportState.Busy
        viewModelScope.launch {
            staged = withContext(Dispatchers.IO) {
                runCatching { PdfPageFiles.create(context, input, changes, extract, append) }.getOrNull()
            }
            val ready = staged != null
            if (ready) {
                outputSuffix = suffix
                pickOutput = true
            } else error = R.string.pdf_edit_failed
            state.value = if (ready) ExportState.Staged else ExportState.Idle
        }
    }

    internal fun save(uri: Uri) {
        val output = staged ?: return
        if (state.value != ExportState.Staged) return
        state.value = ExportState.Busy
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { writePdfCopy(context, output, uri) }.isSuccess }
            if (!saved) error = R.string.pdf_save_failed
            state.value = if (saved) ExportState.Saved else ExportState.Staged
        }
    }

    internal fun split(folder: Uri, filename: String, suffix: String) {
        val input = source ?: return
        val selected = splitPages.toList()
        if (state.value != ExportState.Idle || selected.isEmpty()) return
        state.value = ExportState.Busy
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val output = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
                    selected.forEachIndexed { index, page ->
                        val copy = PdfPageFiles.create(context, input, listOf(page), extract = true)
                        try {
                            val name = editedPdfName(filename, suffix + " " + (index + 1)).removeSuffix(".pdf")
                            val destination = DocumentsContract.createDocument(context.contentResolver, output, "application/pdf", name)
                                ?: throw IOException("File unavailable")
                            try {
                                writePdfCopy(context, copy, destination)
                            } catch (e: Exception) {
                                runCatching { DocumentsContract.deleteDocument(context.contentResolver, destination) }
                                throw e
                            }
                        } finally {
                            copy.delete()
                        }
                    }
                }.isSuccess
            }
            if (!saved) error = R.string.split_failed
            state.value = if (saved) ExportState.Saved else ExportState.Idle
        }
    }

    override fun onCleared() {
        thumbnails.evictAll()
        source?.delete()
        staged?.delete()
    }
}
