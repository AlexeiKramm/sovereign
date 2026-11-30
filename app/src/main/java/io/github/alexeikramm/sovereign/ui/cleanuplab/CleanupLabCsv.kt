package io.github.alexeikramm.sovereign.ui.cleanuplab

import android.content.Context
import android.util.Log
import io.github.alexeikramm.sovereign.cleanup.SeamSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Parsed row from `cleanup_lab_runs.csv`, backward-compatible with pre-raw-seam CSVs. */
data class ParsedLabRunRow(
    val timestamp: String,
    val fixtureId: String,
    val asrModel: String,
    val pauseSeconds: Double,
    val llmModel: String,
    val maxTurns: Int,
    val healing: Int,
    val rawSeam: Boolean,
    val profile: String,
    val units: Int,
    val failedUnits: Int,
    val rawText: String,
    val cleanedText: String,
)

/** Parsed row from `cleanup_lab_units.csv`, backward-compatible with pre-raw-seam CSVs. */
data class ParsedLabUnitRow(
    val timestamp: String,
    val fixtureId: String,
    val asrModel: String,
    val pauseSeconds: Double,
    val llmModel: String,
    val maxTurns: Int,
    val healing: Int,
    val rawSeam: Boolean,
    val profile: String,
    val unitIndex: Int,
    val cleanedOk: Boolean,
    val note: String,
    val seamSource: String,
    val seamFallbackReason: String?,
    val overlapRevised: Boolean,
    val rawUnit: String,
    val modelInput: String,
    val cleanedUnit: String,
)

/**
 * The lab's durable record: one row per **run** (aggregate metrics) and one per **unit** (raw, cleaned,
 * and the context position it ran at), so the whole quality-vs-context analysis can be done off-device.
 *
 * Both files are schema-versioned by their header — a file whose first line differs is rotated aside
 * before the first new row is written, so a schema change cannot silently desync columns.
 */
object CleanupLabCsv {
    const val RUN_FILE = "cleanup_lab_runs.csv"
    const val UNIT_FILE = "cleanup_lab_units.csv"

    private const val TAG = "CleanupLab"

    private val RUN_COLUMNS = listOf(
        "timestamp", "fixture_id", "asr_model", "pause_s", "llm_model", "max_turns", "healing",
        "raw_seam", "profile", "units", "failed_units", "raw_words", "cleaned_words", "removed",
        "changed", "added", "raw_fillers", "leftover_fillers", "filler_removal", "raw_stutters",
        "leftover_stutters", "content_removed", "digits_cleaned", "wall_ms", "asr_active_ms",
        "llm_active_ms", "raw_text", "cleaned_text",
    )
    private val UNIT_COLUMNS = listOf(
        "timestamp", "fixture_id", "asr_model", "pause_s", "llm_model", "max_turns", "healing",
        "raw_seam", "profile", "unit_index", "audio_start_s", "audio_end_s", "tokens_before",
        "tokens_after", "turns_in_context", "rebuilt_after", "rebuild_reason", "cleaned_ok", "note",
        "seam_source", "seam_fallback_reason", "overlap_revised", "active_ms", "ttft_ms",
        "decode_ms", "prompt_tokens", "generated_tokens", "raw_unit", "model_input", "cleaned_unit",
    )

    val RUN_HEADER: String = RUN_COLUMNS.joinToString(",")
    val UNIT_HEADER: String = UNIT_COLUMNS.joinToString(",")

    fun runsFile(context: Context): File? = existing(context, RUN_FILE)
    fun unitsFile(context: Context): File? = existing(context, UNIT_FILE)

    private fun existing(context: Context, name: String): File? =
        File(context.filesDir, name).takeIf { it.isFile && it.length() > 0L }

    /** Appends the aggregate row and every per-unit row for [result]. */
    fun append(context: Context, result: LabRunResult) {
        appendRow(context, RUN_FILE, RUN_HEADER, encodeRun(result))
        for (unit in result.units) {
            appendRow(context, UNIT_FILE, UNIT_HEADER, encodeUnit(result, unit))
        }
        Log.i(TAG, "stored run ${result.config.label}: ${result.units.size} units")
    }

    fun encodeRun(result: LabRunResult): String {
        val m = result.metrics
        return listOf(
            stamp(),
            escape(result.config.fixtureId),
            escape(result.config.asrModelId),
            fmt(result.config.pauseSeconds.toDouble()),
            escape(result.config.llmModelId),
            result.config.maxTurns.toString(),
            result.config.healingSentences.toString(),
            result.config.rawSeam.toString(),
            escape(result.config.profileName),
            m.totalUnits.toString(),
            m.failedUnits.toString(),
            m.rawWords.toString(),
            m.cleanedWords.toString(),
            m.wordsRemoved.toString(),
            m.wordsChanged.toString(),
            m.wordsAdded.toString(),
            m.rawFillers.toString(),
            m.leftoverFillers.toString(),
            fmt(m.fillerRemovalRate),
            m.rawStutters.toString(),
            m.leftoverStutters.toString(),
            m.contentWordsRemoved.toString(),
            m.digitsInCleaned.toString(),
            result.wallMs.toString(),
            result.asrActiveMs.toString(),
            result.llmActiveMs.toString(),
            escape(result.rawText),
            escape(result.cleanedText),
        ).joinToString(",")
    }

    fun encodeUnit(result: LabRunResult, unit: LabUnitResult): String = listOf(
        stamp(),
        escape(result.config.fixtureId),
        escape(result.config.asrModelId),
        fmt(result.config.pauseSeconds.toDouble()),
        escape(result.config.llmModelId),
        result.config.maxTurns.toString(),
        result.config.healingSentences.toString(),
        result.config.rawSeam.toString(),
        escape(result.config.profileName),
        unit.index.toString(),
        fmt(unit.audioStartSeconds.toDouble()),
        fmt(unit.audioEndSeconds.toDouble()),
        unit.tokensBefore.toString(),
        unit.tokensAfter.toString(),
        unit.turnsInConversation.toString(),
        unit.rebuiltAfter.toString(),
        escape(unit.rebuildReason.orEmpty()),
        unit.cleanedOk.toString(),
        escape(unit.note),
        escape(unit.seamSource),
        escape(unit.seamFallbackReason.orEmpty()),
        unit.overlapRevised.toString(),
        unit.activeMs.toString(),
        fmt(unit.ttftMs),
        fmt(unit.decodeTimeMs),
        unit.promptTokens.toString(),
        unit.generatedTokens.toString(),
        escape(unit.rawUnit),
        escape(unit.modelInput),
        escape(unit.cleanedUnit),
    ).joinToString(",")

    /** Parses a runs CSV (current or legacy header without `raw_seam`). */
    fun parseRuns(csvText: String): List<ParsedLabRunRow> {
        val records = parseRecords(csvText)
        if (records.size < 2) return emptyList()
        val index = records.first().withIndex().associate { (i, col) -> col to i }
        fun List<String>.col(name: String): String = index[name]?.let { getOrNull(it) }.orEmpty()
        return records.drop(1).map { row ->
            ParsedLabRunRow(
                timestamp = row.col("timestamp"),
                fixtureId = row.col("fixture_id"),
                asrModel = row.col("asr_model"),
                pauseSeconds = row.col("pause_s").toDoubleOrNull() ?: 0.0,
                llmModel = row.col("llm_model"),
                maxTurns = row.col("max_turns").toIntOrNull() ?: 0,
                healing = row.col("healing").toIntOrNull() ?: 0,
                rawSeam = row.col("raw_seam").equals("true", ignoreCase = true),
                profile = row.col("profile"),
                units = row.col("units").toIntOrNull() ?: 0,
                failedUnits = row.col("failed_units").toIntOrNull() ?: 0,
                rawText = row.col("raw_text"),
                cleanedText = row.col("cleaned_text"),
            )
        }
    }

    /** Parses a units CSV (current or legacy header without raw-seam columns). */
    fun parseUnits(csvText: String): List<ParsedLabUnitRow> {
        val records = parseRecords(csvText)
        if (records.size < 2) return emptyList()
        val index = records.first().withIndex().associate { (i, col) -> col to i }
        fun List<String>.col(name: String): String = index[name]?.let { getOrNull(it) }.orEmpty()
        return records.drop(1).map { row ->
            ParsedLabUnitRow(
                timestamp = row.col("timestamp"),
                fixtureId = row.col("fixture_id"),
                asrModel = row.col("asr_model"),
                pauseSeconds = row.col("pause_s").toDoubleOrNull() ?: 0.0,
                llmModel = row.col("llm_model"),
                maxTurns = row.col("max_turns").toIntOrNull() ?: 0,
                healing = row.col("healing").toIntOrNull() ?: 0,
                rawSeam = row.col("raw_seam").equals("true", ignoreCase = true),
                profile = row.col("profile"),
                unitIndex = row.col("unit_index").toIntOrNull() ?: 0,
                cleanedOk = row.col("cleaned_ok").equals("true", ignoreCase = true),
                note = row.col("note"),
                seamSource = row.col("seam_source").ifEmpty { SeamSource.NONE.name },
                seamFallbackReason = row.col("seam_fallback_reason").ifEmpty { null },
                overlapRevised = row.col("overlap_revised").equals("true", ignoreCase = true),
                rawUnit = row.col("raw_unit"),
                modelInput = row.col("model_input"),
                cleanedUnit = row.col("cleaned_unit"),
            )
        }
    }

    /** Minimal RFC-4180 CSV parser supporting quoted fields, escaped quotes, and embedded newlines. */
    internal fun parseRecords(csvText: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = csvText.length
        while (i < n) {
            val ch = csvText[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < n && csvText[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.clear()
                    }
                    '\r' -> {
                        // handle \r\n or lone \r
                        if (i + 1 < n && csvText[i + 1] == '\n') i++
                        currentRow.add(field.toString())
                        field.clear()
                        if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.clear()
                        if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
        }
        return rows
    }

    private fun appendRow(context: Context, name: String, header: String, line: String) {
        val file = File(context.filesDir, name)
        if (file.isFile && file.length() > 0L && firstLine(file) != header) rotate(file)
        val isNew = !file.isFile || file.length() == 0L
        runCatching { file.appendText(if (isNew) "$header\n$line\n" else "$line\n") }
            .onFailure { Log.e(TAG, "Failed to write $name: ${it.message}") }
        Log.i(TAG, "CSV $name: $line")
    }

    private fun firstLine(file: File): String? =
        runCatching { file.bufferedReader().use { it.readLine() } }.getOrNull()

    private fun rotate(file: File) {
        val target = File(file.parentFile, "${file.nameWithoutExtension}_${stampCompact()}.csv")
        runCatching { file.renameTo(target) }
            .onFailure { Log.w(TAG, "Could not rotate ${file.name}: ${it.message}") }
    }

    private fun stamp(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())

    private fun stampCompact(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun fmt(value: Double): String = String.format(Locale.US, "%.4f", value)

    private fun escape(value: String): String =
        if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
}
