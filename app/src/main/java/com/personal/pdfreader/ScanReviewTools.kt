package com.personal.pdfreader

import android.content.Intent
import android.provider.ContactsContract
import android.text.InputType
import android.widget.EditText
import android.widget.ScrollView
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal fun ScanActivity.digitize(draft: ScanDraft, onlyPage: String? = null) {
    if (onlyPage == null && draft.pages.all { it.text != null }) {
        tell("All pages are digitized. Use Page actions to correct or re-digitize a page.")
        return
    }
    choose("Digitize printed text", ScanLanguage.entries.map { it.label }) { choice ->
        model.recognize(ScanLanguage.entries[choice], onlyPage)
    }
}

internal fun ScanActivity.correctText(page: ScanPage) {
    val lines = ScanExport.visibleLines(page)
    if (lines.isEmpty()) {
        tell("No recognized text on this page.")
        return
    }
    val body = column().apply { setPadding(dp(16), dp(6), dp(16), dp(8)) }
    val fields = lines.mapIndexed { index, line ->
        val hint = if (line.confidence in 0f..<.65f) " · Check recognition" else ""
        body.addView(label("Line ${index + 1}$hint"))
        val field = EditText(this).apply {
            setText(line.value)
            contentDescription = "Recognized line ${index + 1}$hint"
            body.addView(this)
        }
        body.addView(action("Redact line ${index + 1}") {
            val region = listOf((line.left - .008f).coerceAtLeast(0f), (line.top - .008f).coerceAtLeast(0f),
                (line.right + .008f).coerceAtMost(1f), (line.bottom + .008f).coerceAtMost(1f))
            AlertDialog.Builder(this@correctText).setTitle("Redact line ${index + 1}?")
                .setMessage("The exported scan will omit the pixels and recognized text in this area. Review the area in the page preview.")
                .setNegativeButton("Cancel", null).setPositiveButton("Redact") { _, _ ->
                    model.update { draft -> draft.copy(pages = draft.pages.map { current ->
                        if (current.id != page.id) current else {
                            val redacted = current.copy(edit = current.edit.copy(marks = current.edit.marks +
                                ScanMark(MarkKind.Redact, region, android.graphics.Color.BLACK, .01f)))
                            redacted.copy(text = ScanExport.visibleLines(redacted))
                        }
                    }) }
                    (body.tag as? AlertDialog)?.dismiss()
                }.show()
        })
        field
    }
    AlertDialog.Builder(this).setTitle("Correct recognized text")
        .setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Apply") { _, _ ->
            val corrected = lines.zip(fields).map { (line, field) ->
                line.copy(value = field.text.toString().lineSequence().joinToString(" "), confidence = 1f)
            }
            model.update { draft -> draft.copy(pages = draft.pages.map {
                if (it.id == page.id) it.copy(text = corrected) else it
            }) }
        }.create().also { body.tag = it }.show()
}

internal fun ScanActivity.contact(page: ScanPage) {
    if (page.text != null) {
        showContact(ScanExport.visibleLines(page))
        return
    }
    model.run("Reading business card…", cancellable = true) {
        val bitmap = ScanImages.render(model.store.source(page), page.edit, 2200)
        val lines = try { ScanOcr(ScanLanguage.Latin).use { ScanExport.visibleLines(page, it.lines(bitmap)) } }
            finally { bitmap.recycle() }
        withContext(Dispatchers.Main) { if (!isDestroyed) showContact(lines) }
    }
}

private fun ScanActivity.showContact(lines: List<ScanLine>) {
    val values = lines.map { it.value.trim() }.filter(String::isNotBlank)
    val emailPattern = Regex("[A-Z0-9._%+\\-]+@[A-Z0-9.\\-]+\\.[A-Z]{2,}", RegexOption.IGNORE_CASE)
    val phonePattern = Regex("(?:\\+?\\d[() .-]*){7,}\\d")
    val email = values.firstNotNullOfOrNull { emailPattern.find(it)?.value }.orEmpty()
    val phone = values.firstNotNullOfOrNull { phonePattern.find(it)?.value }.orEmpty()
    val names = values.filter { it.any(Char::isLetter) && !emailPattern.containsMatchIn(it) &&
        !phonePattern.containsMatchIn(it) && !it.contains("www.", ignoreCase = true) }
    val guess = listOf(names.firstOrNull().orEmpty(), names.getOrNull(1).orEmpty(), phone, email)
    val labels = listOf("Name", "Organization", "Phone", "Email")
    val body = column().apply { setPadding(dp(16), 0, dp(16), 0) }
    val fields = labels.zip(guess).map { (label, value) ->
        body.addView(this.label(label))
        EditText(this).apply { setText(value); hint = label; body.addView(this) }
    }
    AlertDialog.Builder(this).setTitle("Review contact")
        .setView(ScrollView(this).apply { addView(body) }).setNegativeButton("Cancel", null)
        .setPositiveButton("Open contact editor") { _, _ ->
            val keys = listOf(ContactsContract.Intents.Insert.NAME, ContactsContract.Intents.Insert.COMPANY,
                ContactsContract.Intents.Insert.PHONE, ContactsContract.Intents.Insert.EMAIL)
            val intent = Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
            keys.zip(fields).forEach { (key, field) -> intent.putExtra(key, field.text.toString()) }
            launchPicker { startActivity(intent) }
        }.show()
}

internal fun ScanActivity.exportOptions(draft: ScanDraft, share: Boolean) {
    val ids = draft.pages.filter { it.mode == ScanMode.Id }
    if (ids.isNotEmpty()) {
        val front = ids.filter { it.side == "Front" }
        val back = ids.filter { it.side == "Back" }
        val options = listOf("All pages" to draft.pages) +
            listOf("ID front" to front, "ID back" to back, "Both ID sides" to ids.takeIf {
                front.isNotEmpty() && back.isNotEmpty()
            }.orEmpty()).filter { it.second.isNotEmpty() }
        choose("Pages to export", options.map { it.first }) { index -> formats(draft.copy(pages = options[index].second), share) }
    } else formats(draft, share)
}

private fun ScanActivity.formats(draft: ScanDraft, share: Boolean) {
    val recognized = draft.pages.all { it.text != null }
    val offers = mutableListOf<Pair<String, () -> Unit>>()
    offers.add("Standard PDF" to { pdfSettings(draft, share, false, false) })
    if (recognized) offers.add("Searchable PDF" to { pdfSettings(draft, share, true, false) })
    offers.add("Compressed PDF" to { pdfSettings(draft, share, recognized, true) })
    if (recognized && draft.pages.any { ScanExport.visibleLines(it).any { line -> line.value.isNotBlank() } }) {
        offers.add("Word document (.docx)" to { previewOffice(draft, share, ScanFormat.Word) })
        if (ScanOffice.rows(draft).any { it.size > 1 }) {
            offers.add("Excel table (.xlsx)" to { previewOffice(draft, share, ScanFormat.Excel) })
        }
        offers.add("PowerPoint slides (.pptx)" to { previewOffice(draft, share, ScanFormat.PowerPoint) })
    }
    choose(if (share) "Share scan" else "Save scan", offers.map { it.first }) { offers[it].second() }
}

private fun ScanActivity.pdfSettings(draft: ScanDraft, share: Boolean, searchable: Boolean, compressed: Boolean) {
    val body = column().apply { setPadding(dp(20), dp(6), dp(20), dp(8)) }
    if (draft.pages.any { page -> page.edit.marks.any { it.kind == MarkKind.Redact } }) {
        body.addView(label("Marked regions will be permanently removed from this copy. The private draft keeps its original images."))
    }
    if (!searchable) body.addView(label("This PDF contains page images. Digitize the draft to add searchable text."))
    val quality = SeekBar(this).apply {
        max = 65
        progress = 35
        contentDescription = "Compression quality from 30 to 95"
    }
    if (compressed) {
        body.addView(label("Image quality"))
        body.addView(quality)
    }
    val password = EditText(this).apply {
        hint = "Optional open password"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine()
    }
    body.addView(password)
    val dialog = AlertDialog.Builder(this).setTitle(if (share) "Prepare PDF to share" else "PDF settings")
        .setView(body).setNegativeButton("Cancel", null)
        .setPositiveButton(if (share) "Share" else "Choose location", null).create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = password.text.toString()
            if (value.toByteArray().size > 127) {
                password.error = "Use a password up to 127 UTF-8 bytes."
            } else {
                dialog.dismiss()
                export(draft, share, ScanFormat.Pdf, searchable, if (compressed) quality.progress + 30 else 96, value)
            }
        }
    }
    dialog.show()
}

private fun ScanActivity.previewOffice(draft: ScanDraft, share: Boolean, format: ScanFormat) {
    val sample = if (format == ScanFormat.Excel) {
        ScanOffice.rows(draft).take(14).joinToString("\n") { it.joinToString("   |   ") }
    } else draft.pages.flatMap { ScanExport.visibleLines(it) }.take(14).joinToString("\n") { it.value }
    AlertDialog.Builder(this).setTitle("Preview reconstructed content")
        .setMessage(sample.take(1600))
        .setNegativeButton("Cancel", null)
        .setPositiveButton(if (share) "Share" else "Choose location") { _, _ ->
            export(draft, share, format)
        }.show()
}

private fun ScanActivity.export(draft: ScanDraft, share: Boolean, format: ScanFormat,
    searchable: Boolean = false, quality: Int = 96, password: String = "") {
    model.run("Preparing ${format.suffix.uppercase()}…", cancellable = true) {
        val output = ScanExport.stage(applicationContext, draft.name, format)
        try {
            if (format == ScanFormat.Pdf) {
                ScanExport.pdf(applicationContext, draft, model.store, output, searchable, quality, password, model::report)
            } else ScanOffice.write(draft, model.store, output, model::report)
            coroutineContext.ensureActive()
            model.prepared.value = output to share
        } catch (error: Throwable) {
            output.file.delete()
            output.file.parentFile?.delete()
            throw error
        }
    }
}

internal fun ScanActivity.assistant(draft: ScanDraft) {
    data class Evidence(val page: Int, val value: String, val words: Set<String>)
    val common = setOf("this", "that", "what", "where", "when", "which", "there", "with", "about", "from", "does")
    fun terms(value: String) = Regex("[\\p{L}\\p{M}\\p{N}]+").findAll(value.lowercase())
        .map { it.value }.filter { it.length > 2 && it !in common }.toSet()
    val passages = draft.pages.flatMapIndexed { i, page ->
        ScanExport.visibleLines(page).mapNotNull {
            val value = it.value.trim()
            value.takeIf { it.length >= 12 }?.let { Evidence(i + 1, it, terms(it)) }
        }
    }
    if (passages.isEmpty()) { tell("Digitize readable text to use the document assistant."); return }
    fun excerpts(data: List<Evidence>) = data.joinToString("\n\n") { "Page ${it.page} · ${it.value}" }
    val frequency = passages.flatMap { it.words }.groupingBy { it }.eachCount()
    val highlights = passages.sortedByDescending { line ->
        line.words.sumOf { frequency[it] ?: 0 }.toDouble() / maxOf(1, line.words.size)
    }.distinctBy { it.value }.take(6).sortedBy { it.page }
    val canGenerate = ScanLocalAssistant.available(this) && ScanLocalAssistant.file(this).isFile
    val options = listOf("Summarize", "Key points", "Find evidence for a question", "Draft email", "Draft next steps",
        "Local model settings") +
        if (canGenerate) listOf("Generate with local model") else emptyList()
    choose("Document assistant", options) { choice ->
        when (choice) {
            0, 1 -> AlertDialog.Builder(this).setTitle(if (choice == 0) "Extractive summary" else "Key excerpts")
                .setMessage(excerpts(highlights.take(if (choice == 0) 4 else 6)))
                .setPositiveButton("Done", null).show()
            2 -> editText("Ask about the document", "") { question ->
                val keywords = terms(question)
                val ranked = passages.map { it to it.words.intersect(keywords).size }
                    .filter { it.second >= maxOf(1, (keywords.size + 1) / 2) }
                    .sortedByDescending { it.second }.take(4).map { it.first }
                val dialog = AlertDialog.Builder(this).setTitle("Document evidence")
                    .setMessage(if (ranked.isEmpty()) "The document text does not support an answer to this question."
                        else excerpts(ranked)).setNegativeButton("Done", null)
                if (canGenerate && ranked.isNotEmpty()) dialog.setPositiveButton("Draft answer") { _, _ ->
                    generateFromEvidence("Answer this question from the excerpts: ${question.take(320)}", excerpts(ranked))
                }
                dialog.show()
            }
            3, 4 -> {
                val body = if (choice == 3) {
                    "Subject: ${draft.name}\n\nHi,\n\nHere are the details from the document:\n\n${excerpts(highlights.take(4))}\n\nThanks,"
                } else "Review these excerpts and add the actions, owners, and dates:\n\n${excerpts(highlights.take(4))}"
                editText(if (choice == 3) "Edit email draft" else "Edit next steps", body) { value ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Document draft", value))
                    tell("Draft copied.")
                }
            }
            5 -> localModelSettings()
            6 -> localGeneration(excerpts(highlights))
        }
    }
}

private fun ScanActivity.localModelSettings() {
    val file = ScanLocalAssistant.file(this)
    val available = ScanLocalAssistant.available(this)
    val dialog = AlertDialog.Builder(this).setTitle("Offline assistant model")
        .setMessage(ScanLocalAssistant.details(this))
        .setNegativeButton("Close", null)
    if (available) {
        dialog.setPositiveButton(if (file.isFile) "Replace model" else "Import model") { _, _ -> chooseAssistantModel() }
    }
    if (file.isFile) dialog.setNeutralButton("Remove model") { _, _ ->
        AlertDialog.Builder(this).setTitle("Remove the imported local model?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                model.run("Removing local model…") {
                    if (!file.delete() && file.exists()) throw java.io.IOException("Could not remove the model file.")
                }
            }.show()
    }
    dialog.show()
}

private fun ScanActivity.localGeneration(evidence: String) {
    val options = listOf("Summarize", "Pull out key points", "Draft email", "Draft next steps")
    choose("Generate with local model", options) { index ->
        val instruction = when (index) {
            0 -> "Write a short summary of the document."
            1 -> "List the important points stated in the document."
            2 -> "Draft an email with a subject line about the document."
            else -> "Draft next steps supported by the document."
        }
        generateFromEvidence(instruction, evidence)
    }
}

private fun ScanActivity.generateFromEvidence(instruction: String, evidence: String) {
    model.run("Generating locally…") {
        val result = ScanLocalAssistant.generate(applicationContext, instruction, evidence)
        withContext(Dispatchers.Main) {
            if (!isDestroyed) {
                editText("Review generated text and source excerpts", "$result\n\nSources\n$evidence") { reviewed ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Document draft", reviewed))
                    tell("Reviewed text copied.")
                }
            }
        }
    }
}
