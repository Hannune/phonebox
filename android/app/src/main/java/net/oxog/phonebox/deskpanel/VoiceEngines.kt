package net.oxog.phonebox.deskpanel

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Builds the `voiceEngines` JSON the voice-chat widget renders its settings screen from (spec section C). */
object VoiceEngines {
    data class Entry(
        val id: String,
        val label: String,
        val kind: String,
        val needsDownload: Boolean,
        /** [VoiceModelStore] ids backing this entry; empty for an engine that needs no download (e.g. android_builtin).
         * Supertonic 2 is 4 files under one engine id, so this is not always a single id. */
        val modelIds: List<String> = emptyList(),
        val available: Boolean = true,
        val unavailableReason: String = "",
    )

    private val STT_ENTRIES = listOf(
        Entry("android_builtin", "Phone's built-in speech recognition", "android_speechrecognizer", needsDownload = false),
        Entry("whisper_tiny", "Whisper tiny", "whisper_cpp", needsDownload = true, modelIds = listOf("whisper_tiny")),
        Entry("whisper_base", "Whisper base", "whisper_cpp", needsDownload = true, modelIds = listOf("whisper_base")),
        Entry("whisper_small", "Whisper small", "whisper_cpp", needsDownload = true, modelIds = listOf("whisper_small")),
        Entry(
            "whisper_large_v3_turbo_q5_0", "Whisper large-v3-turbo (compressed)", "whisper_cpp",
            needsDownload = true, modelIds = listOf("whisper_large_v3_turbo_q5_0"),
        ),
    )

    private val SUPERTONIC2_MODEL_IDS = listOf(
        "supertonic2_text_encoder", "supertonic2_duration_predictor", "supertonic2_vector_estimator", "supertonic2_vocoder",
    )

    private val TTS_ENTRIES_STATIC = listOf(
        Entry("android_builtin", "Phone's built-in text-to-speech", "android_tts", needsDownload = false),
        Entry("melotts_korean", "MeloTTS-Korean", "melotts", needsDownload = false,
            available = false, unavailableReason = "No official ONNX conversion to run on the phone"),
    )

    /** The [VoiceModelStore] ids behind one widget-facing engine id, for download/delete/cancel bridge calls. */
    fun modelIdsFor(kind: String, id: String): List<String> =
        if (kind == "tts" && id == "supertonic2") SUPERTONIC2_MODEL_IDS
        else (if (kind == "stt") STT_ENTRIES else ttsEntries()).find { it.id == id }?.modelIds ?: emptyList()

    /** True if [id] exists for [kind], is marked available, and (when it needs one) its model is fully downloaded. */
    fun isSelectable(context: Context, kind: String, id: String): Boolean {
        val entry = (if (kind == "stt") STT_ENTRIES else if (kind == "tts") ttsEntries() else return false).find { it.id == id } ?: return false
        if (!entry.available) return false
        if (!entry.needsDownload) return true
        return entry.modelIds.isNotEmpty() && entry.modelIds.all { VoiceModelStore.isDownloaded(context, it) }
    }

    private fun ttsEntries(): List<Entry> {
        val supertonic2 = Entry(
            "supertonic2", "Supertonic 2", "supertonic2_onnx", needsDownload = true, modelIds = SUPERTONIC2_MODEL_IDS,
            available = Build.VERSION.SDK_INT >= 24,
            unavailableReason = if (Build.VERSION.SDK_INT < 24) "Needs Android 7.0 or later" else "",
        )
        return listOf(TTS_ENTRIES_STATIC[0], supertonic2, TTS_ENTRIES_STATIC[1])
    }

    private fun bytesFor(entry: Entry): Long = entry.modelIds.sumOf { VoiceModelStore.modelInfo(it)?.bytes ?: 0L }

    private fun entryJson(context: Context, entry: Entry): JSONObject {
        val downloadedBytes = entry.modelIds.sumOf { VoiceModelStore.downloadedBytes(context, it) }
        val downloaded = entry.modelIds.isNotEmpty() && entry.modelIds.all { VoiceModelStore.isDownloaded(context, it) }
        return JSONObject()
            .put("id", entry.id)
            .put("label", entry.label)
            .put("kind", entry.kind)
            .put("needsDownload", entry.needsDownload)
            .put("downloaded", if (entry.needsDownload) downloaded else true)
            .put("bytes", bytesFor(entry))
            .put("downloadedBytes", downloadedBytes)
            .put("available", entry.available)
            .put("unavailableReason", entry.unavailableReason)
    }

    fun toJson(context: Context): String {
        val sttArray = JSONArray()
        STT_ENTRIES.forEach { sttArray.put(entryJson(context, it)) }
        val ttsArray = JSONArray()
        ttsEntries().forEach { ttsArray.put(entryJson(context, it)) }
        val selected = JSONObject()
            .put("stt", VoiceTtsPrefs.sttEngineId(context))
            .put("tts", VoiceTtsPrefs.ttsEngineId(context))
        return JSONObject()
            .put("stt", sttArray)
            .put("tts", ttsArray)
            .put("selected", selected)
            .toString()
    }
}
