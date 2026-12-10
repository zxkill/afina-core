package dev.afina.core.tts.local

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.afina.core.ModelStore
import dev.afina.core.wavBytes
import dev.afina.core.tts.TtsCapabilities
import dev.afina.core.tts.TtsChunk
import dev.afina.core.tts.TtsConfig
import dev.afina.core.tts.TtsEngine
import dev.afina.core.tts.TtsVoiceProfile
import dev.afina.core.tts.local.bin.StressBin
import dev.afina.core.tts.local.stress.Emoji
import dev.afina.core.tts.local.stress.HardE
import dev.afina.core.tts.local.stress.Marks
import dev.afina.core.tts.local.stress.Morph
import dev.afina.core.tts.local.stress.Normalizer
import dev.afina.core.tts.local.stress.Replacements
import dev.afina.core.tts.local.stress.Rules
import dev.afina.core.tts.local.stress.SentenceType
import dev.afina.core.tts.local.stress.Stress
import dev.afina.core.tts.local.stress.StressModels
import dev.afina.core.tts.local.stress.SymbolNames
import dev.afina.core.tts.local.text.YoDict
import de.voize.pytorch.IValue
import de.voize.pytorch.LiteModuleLoader
import de.voize.pytorch.PyTorchAndroid
import de.voize.pytorch.Module as LiteModule
import de.voize.pytorch.Tensor
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module as EtModule
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.exp

/**
 * In-process Silero v5_5_ru. The model pack lives in external app files
 * (`models/tts/silero-local`) so the APK stays small. If the pack is missing,
 * the gateway keeps using RuVoice as a fallback.
 */
class SileroLocalEngine(private val context: Context) : TtsEngine {
    override val id: String = "silero-local"
    override val displayName: String = "Silero Local (в процессе)"

    private var mel: LiteModule? = null
    private var head: LiteModule? = null
    private var accentor: LiteModule? = null
    private var homo: LiteModule? = null
    private var backbone: EtModule? = null
    private var data: SileroData? = null
    private var yo: YoDict? = null
    private var morph: Morph? = null
    private var stress: Stress? = null
    private var stressDict: Map<String, String> = emptyMap()
    private var replacements: Replacements? = null
    private var hardE: HardE? = null
    private val builtinStressFixes = mapOf(
        "обеспечение" to "обесп+ечение",
        "обеспечения" to "обесп+ечения",
        "обеспечению" to "обесп+ечению",
        "обеспечением" to "обесп+ечением",
        "обеспечении" to "обесп+ечении",
        "обеспечить" to "обесп+ечить",
        "обеспечивает" to "обесп+ечивает",
        "обеспечивают" to "обесп+ечивают",
        "феномен" to "фен+омен",
        "феномена" to "фен+омена",
        "феномену" to "фен+омену",
        "феноменом" to "фен+оменом",
        "феномене" to "фен+омене",
        "щавель" to "щав+ель",
        "щавеля" to "щав+еля",
        "щавелю" to "щав+елю",
        "щавелем" to "щав+елем",
        "щавеле" to "щав+еле",
        "создал" to "с+оздал",
        "создали" to "с+оздали",
        "продал" to "пр+одал",
        "продали" to "пр+одали",
        "комбайнер" to "комб+айнер",
        "комбайнеры" to "комб+айнеры",
        "пуловер" to "пул+овер",
        "пуловеры" to "пул+оверы",
    )
    private var caps: TtsCapabilities? = null
    private var voiceId = VOICE
    private val normalizerRules = Rules()
    @Volatile private var cancelled = false

    private val dir: File get() = ModelStore.sileroLocalDir(context)

    private val stressModels = object : StressModels {
        override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> {
            val module = accentor ?: throw IllegalStateException("Silero Local не загружен")
            val out = module.forward(
                IValue.listFrom(*words.map { IValue.from(it) }.toTypedArray()),
            )
            val parts = if (out.isTuple) out.toTuple() else arrayOf(out)
            val stress = softmaxRows(parts[0].toTensor())
            val yo = parts.getOrNull(1)?.takeIf { it.isTensor }?.let { softmaxRows(it.toTensor()) }
                ?: Array(stress.size) { FloatArray(0) }
            return stress to yo
        }

        override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray): FloatArray? {
            val module = homo ?: return null
            val data = data ?: return null
            if (ids.isEmpty()) return FloatArray(0)
            val b = ids.size
            val len = ids.maxOf { it.size }
            val flat = LongArray(b * len) { data.bertPad.toLong() }
            for ((i, row) in ids.withIndex()) row.copyInto(flat, i * len)
            val logits = module.forward(
                IValue.from(Tensor.fromBlob(flat, longArrayOf(b.toLong(), len.toLong()))),
                IValue.from(Tensor.fromBlob(starts, longArrayOf(b.toLong()))),
                IValue.from(Tensor.fromBlob(ends, longArrayOf(b.toLong()))),
            ).toTensor().dataAsFloatArray
            return FloatArray(b) { (1.0 / (1.0 + exp(-logits[it].toDouble()))).toFloat() }
        }
    }

    override fun isInstalled(): Boolean = REQUIRED_FILES.all { File(dir, it).isFile }

    override suspend fun load(config: TtsConfig): TtsCapabilities {
        release()
        val dir = dir
        val missing = REQUIRED_FILES.filter { !File(dir, it).isFile }
        require(missing.isEmpty()) { "Silero Local model pack missing: ${missing.joinToString()}" }
        val bin = StressBin.File(
            ByteBuffer.wrap(File(dir, "stress.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN),
        )
        data = SileroData(bin)
        yo = YoDict(data!!.yo)
        stressDict = loadStressDict(context) + builtinStressFixes
        replacements = loadReplacements(context)
        hardE = runCatching {
            HardE(context.assets.open("normalizer/hard_e.txt").bufferedReader(Charsets.UTF_8).readLines())
        }.getOrNull()
        morph = File(dir, "morph.bin").takeIf { it.isFile }?.let { Morph.open(it) }
        Normalizer.morph = morph
        Emoji.shared = runCatching {
            Emoji.open(context, "normalizer/emoji_ru.tsv")
        }.getOrNull()
        SymbolNames.cldr = runCatching {
            SymbolNames.open(context, "normalizer/symbols_ru.tsv")
        }.getOrNull()
        // de.voize PyTorch 2.8 uses PyTorchAndroid for the global thread pool.
        PyTorchAndroid.setNumThreads(THREADS)
        mel = LiteModuleLoader.load(File(dir, "tts_mel.ptl").absolutePath)
        head = LiteModuleLoader.load(File(dir, "head.ptl").absolutePath)
        accentor = LiteModuleLoader.load(File(dir, "accentor.ptl").absolutePath)
        homo = File(dir, "homo.ptl").takeIf { it.isFile }?.let { LiteModuleLoader.load(it.absolutePath) }
        backbone = EtModule.load(
            File(dir, "backbone.pte").absolutePath,
            EtModule.LOAD_MODE_FILE,
            THREADS,
        )
        stress = Stress(data!!, stressModels, userDict = stressDict, morph = morph, yo = yo)
        Log.i(
            TAG,
            "loaded model pack, morph=${morph != null}, gram=${data!!.gram.size}, " +
                "homo=${homo != null}, stressDict=${stressDict.size}",
        )
        voiceId = VOICE
        caps = TtsCapabilities(
            engine = id,
            model = "Silero v5_5_ru (in-process)",
            available = true,
            nativeNormalization = true,
            stress = true,
            yo = true,
            expressive = false,
            ssml = false,
            pauses = false,
            prosody = false,
            streaming = true,
            voices = listOf(
                TtsVoiceProfile(VOICE, "Ксения (локально)", "ru-RU", id, 48_000, "female"),
            ),
            sampleRate = 48_000,
            sampleRates = listOf(24_000, 48_000),
        )
        return caps!!
    }

    override fun capabilities(): TtsCapabilities? = caps
    override fun voices(): List<TtsVoiceProfile> = caps?.voices ?: emptyList()
    override fun currentVoice(): String = voiceId

    override suspend fun synthesize(text: String, voice: String?, speed: Float): TtsChunk {
        val engineMel = mel ?: throw IllegalStateException("Silero Local не загружен")
        val engineHead = head ?: throw IllegalStateException("Silero Local не загружен")
        val engineBackbone = backbone ?: throw IllegalStateException("Silero Local не загружен")
        val data = data ?: throw IllegalStateException("Silero Local не загружен")
        val stress = stress ?: throw IllegalStateException("Silero Local не загружен")
        cancelled = false
        val normalized = runCatching {
            // RuVoice reads bare "19:23" as two numbers; our time renderer
            // produces the natural "девятнадцать часов двадцать три минуты".
            val source = replacements?.apply(text) ?: text
            val prepared = RussianNormalizer.normalizeMoney(RussianNormalizer.normalizeTimes(source))
            cleanupCompounds(Normalizer.prepare(prepared, data.allowed, normalizerRules))
        }.getOrElse { e ->
            Log.w(TAG, "normalizer failed: ${e.message}")
            RussianNormalizer.normalize(text)
        }
        val sentences = splitSentences(normalized)
        val started = SystemClock.elapsedRealtimeNanos()
        var firstChunkMs = 0.0
        val parts = mutableListOf<FloatArray>()
        for ((index, sentence) in sentences.withIndex()) {
            if (cancelled) break
            if (sentence.none { it.isLetterOrDigit() }) continue
            val marked = if (normalizerRules.on("exclaim")) Marks.exclaim(sentence) else sentence
            val question = SentenceType.classify(marked, data, normalizerRules)
            val withQuestion = if (normalizerRules.on("question") && question == "general_q") {
                Marks.question(marked, morph)
            } else {
                marked
            }
            val marks = Marks.parse(withQuestion, normalizerRules.focusLevel)
            val (accented, _) = stress.modelEnd(stress.apply(marks.text))
            val spoken = stress.clusterOnset(stress.stretchShort(accented))
            val forModel = stress.forModel(spoken)
            val modeled = hardE?.apply(forModel, marks.text) ?: forModel
            val lower = modeled.lowercase()
            val seq = data.sequence(lower)
            if (seq.size <= 2) continue
            val type = SentenceType.classify(marks.text, data, normalizerRules)
            val typeIds = SentenceType.typeIds(lower, type, seq.size, data)
            val aligned = Marks.align(marks.words, lower, seq.size, data.sym)
            val audio = synthesizeSeq(engineMel, engineHead, engineBackbone, seq, data, typeIds, aligned)
            if (firstChunkMs == 0.0) {
                firstChunkMs = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
            }
            parts += audio
            if (index != sentences.lastIndex) parts += FloatArray(SAMPLE_RATE / 10)
        }
        val totalMs = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
        val audio = concat(parts)
        val audioMs = audio.size * 1000.0 / SAMPLE_RATE
        Log.i(
            TAG,
            String.format(
                Locale.US,
                "synthesize chars=%d sentences=%d total=%.0fms first=%.0fms audio=%.0fms rtf=%.3f",
                text.length, sentences.size, totalMs, firstChunkMs, audioMs,
                if (audioMs > 0) totalMs / audioMs else 0.0,
            ),
        )
        return TtsChunk(
            wav = audio.wavBytes(SAMPLE_RATE),
            sampleRate = SAMPLE_RATE,
            text = text,
            firstChunkMs = firstChunkMs,
            totalMs = totalMs,
            audioMs = audioMs,
            engine = id,
            voice = voiceId,
        )
    }

    private fun synthesizeSeq(
        mel: LiteModule,
        head: LiteModule,
        backbone: EtModule,
        seq: LongArray,
        data: SileroData,
        typeIds: LongArray,
        aligned: Marks.Aligned,
    ): FloatArray {
        val n = seq.size.toLong()
        val speakerId = data.speakers["kseniya"] ?: 2
        val args = arrayListOf(
            IValue.from(Tensor.fromBlob(seq, longArrayOf(1, n))),
            IValue.from(Tensor.fromBlob(longArrayOf(speakerId.toLong()), longArrayOf(1))),
            IValue.from(SAMPLE_RATE.toLong()),
            if (aligned.symbDurs.isEmpty()) IValue.optionalNull()
            else IValue.dictLongKeyFrom(aligned.symbDurs.mapValues { IValue.from(it.value) }),
            IValue.from(Tensor.fromBlob(aligned.rates, longArrayOf(1, n))),
            IValue.from(Tensor.fromBlob(aligned.pitches, longArrayOf(1, n))),
            IValue.optionalNull(),
            IValue.optionalNull(),
            IValue.from("cpu"),
            IValue.from(-1L),
            IValue.from(false),
            IValue.from(Tensor.fromBlob(typeIds, longArrayOf(1, n))),
            if (aligned.focus.all { it == 0L }) IValue.optionalNull()
            else IValue.from(Tensor.fromBlob(aligned.focus, longArrayOf(1, n))),
        )
        val melOut = mel.forward(*args.toTypedArray()).toTuple()
        val melTensor = melOut[0].toTensor()
        val hidden = backbone.forward(
            EValue.from(
                org.pytorch.executorch.Tensor.fromBlob(
                    melTensor.dataAsFloatArray,
                    melTensor.shape(),
                ),
            ),
        )[0].toTensor()
        return head.forward(
            IValue.from(Tensor.fromBlob(hidden.dataAsFloatArray, hidden.shape())),
            IValue.from(SAMPLE_RATE.toLong()),
            IValue.from(0.0),
            IValue.from(true),
        ).toTensor().dataAsFloatArray
    }

    private fun splitSentences(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return listOf("")
        return Regex("(?<=[.!?…])\\s+").split(trimmed)
            .map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(trimmed) }
    }

    private fun softmaxRows(t: Tensor): Array<FloatArray> {
        val rows = t.shape()[0].toInt()
        val cols = t.shape()[1].toInt()
        val data = t.dataAsFloatArray
        return Array(rows) { r ->
            val row = FloatArray(cols) { data[r * cols + it] }
            val max = row.max()
            val e = row.map { exp((it - max).toDouble()) }
            val sum = e.sum()
            FloatArray(cols) { (e[it] / sum).toFloat() }
        }
    }

    private fun concat(parts: List<FloatArray>): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, offset, part.size)
            offset += part.size
        }
        return out
    }

    private fun cleanupCompounds(text: String): String = text
        .replace("шт+ото", "шт+о-то")
        .replace("штото", "што-то")
        .replace("шт+онибудь", "шт+о-нибудь")
        .replace("штонибудь", "што-нибудь")
        .replace("шт+олибо", "шт+о-либо")
        .replace("штолибо", "што-либо")

    private fun loadStressDict(context: Context): Map<String, String> {
        val started = SystemClock.elapsedRealtime()
        val map = HashMap<String, String>(160_000)
        runCatching {
            context.assets.open("normalizer/stress.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val text = line.trim()
                    if (text.isEmpty() || text.startsWith("#")) continue
                    var i = 0
                    while (i < text.length && !text[i].isWhitespace()) i++
                    if (i >= text.length) continue
                    var j = i
                    while (j < text.length && text[j].isWhitespace()) j++
                    var k = j
                    while (k < text.length && !text[k].isWhitespace()) k++
                    if (j >= text.length) continue
                    map[text.substring(0, i).lowercase()] = text.substring(j, k).lowercase()
                }
            }
        }.onFailure { Log.w(TAG, "stress dictionary failed: ${it.message}") }
        Log.i(TAG, "stress dictionary: ${map.size} words, ${SystemClock.elapsedRealtime() - started} ms")
        return map
    }

    private fun loadReplacements(context: Context): Replacements? {
        val started = SystemClock.elapsedRealtime()
        return runCatching {
            context.assets.open("normalizer/replacements.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                Replacements.parse(lines.toList())
            }
        }.onSuccess {
            Log.i(TAG, "replacements: ${SystemClock.elapsedRealtime() - started} ms")
        }.onFailure {
            Log.w(TAG, "replacements failed: ${it.message}")
        }.getOrNull()
    }

    override fun stop() {
        cancelled = true
    }

    @Synchronized
    override fun release() {
        cancelled = true
        runCatching { accentor?.destroy() }
        runCatching { homo?.destroy() }
        runCatching { mel?.destroy() }
        runCatching { head?.destroy() }
        runCatching { backbone?.destroy() }
        accentor = null
        homo = null
        mel = null
        head = null
        backbone = null
        data = null
        yo = null
        morph = null
        stress = null
        stressDict = emptyMap()
        replacements = null
        hardE = null
        Normalizer.morph = null
        caps = null
    }

    companion object {
        private const val TAG = "SileroLocal"
        private const val SAMPLE_RATE = 48_000
        private const val THREADS = 5
        private const val VOICE = "kseniya-local"
        private val REQUIRED_FILES = listOf(
            "tts_mel.ptl", "head.ptl", "backbone.pte", "accentor.ptl", "stress.bin",
        )
    }
}
