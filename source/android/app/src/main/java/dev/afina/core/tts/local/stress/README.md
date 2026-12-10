# Russian text layer (adapted from RuVoice)

These files are a reduced port of the RuVoice text layer:

- `Normalizer.kt` — full Russian normalization: numbers, dates, times, units,
  currency, abbreviations, phones, Roman numerals, URLs, emoji and punctuation.
- `Stress.kt` — grammar, homographs, ё restoration, accentor and user dictionary.
- `Abbrev.kt` — abbreviation and letter-name expansion.
- `Declension.kt` — cardinal/ordinal declension (`Case` lives here).
- `Emoji.kt` — CLDR emoji names (`emoji_ru.tsv`).
- `SoftSignGender.kt` — gender of soft-sign nouns.
- `SymbolNames.kt` — spoken names for punctuation/symbols (`symbols_ru.tsv`).
- `Morph.kt` — memory-mapped morphological tags (`morph.bin`).
- `BertTokenizer.kt` — BERT word-piece tokenizer for the homograph model.
- `HardE.kt` — твёрдое произношение `е` (`hard_e.txt`).
- `Replacements.kt` — системные замены RuVoice (`replacements.txt`).
- `Marks.kt` — focus `*слово*`, `{prosody}`/`{pause}` разметка и выравнивание
  по символам модели.
- `SentenceType.kt` — классификация `st`/`wh_q`/`general_q`/`alternative_q`/
  `tag_q`/`exclam` и `type_ids`.
- `Intonation.kt` — подъём/падение тона (для языков без `type_ids`; в русском
  используется модель).
- `Rules.kt` — rule switch with RuVoice-compatible defaults.

Assets used by the normalizer:

```
source/android/app/src/main/assets/normalizer/emoji_ru.tsv
source/android/app/src/main/assets/normalizer/symbols_ru.tsv
source/android/app/src/main/assets/normalizer/stress.txt
source/android/app/src/main/assets/normalizer/replacements.txt
source/android/app/src/main/assets/normalizer/hard_e.txt
```

Upstream: RuVoice TTS by ru.kost (`https://github.com/ru-kost/RuVoice`), files
under `app/src/main/java/ru/kost/ruvoice/text/`.

License: **CC BY-NC-SA 4.0**, same as RuVoice and Silero. Attribution and
share-alike are required; commercial use is not permitted without a separate
agreement.

Local changes:

- Packages renamed to `dev.afina.core.tts.local.stress`.
- Removed the language-layer (`Layers`/`TextLayer`) and `HardE` dependencies;
  the engine feeds already normalized Russian text and the normalizer only uses
  the Russian path.
- The neural homograph model is optional (`homo.ptl`). Without it, phrase rules
  from `stress.bin` are applied and unresolved words are left to the accentor.
- `Normalizer.morph` and `YoDict.shared` defaults were replaced with values
  supplied by `SileroLocalEngine`.
- `SileroLocalEngine` pre-renders times (`19:23` → «девятнадцать часов двадцать
  три минуты») and money with space-separated thousands before calling the full
  normalizer.
- The 114k-word RuVoice stress dictionary (`stress.txt`) is loaded into
  `Stress.userDict`; a small built-in correction map covers common model misses
  (`обеспечение`, `феномен`, `щавель`, `создал`, `продал`, …).
- System replacements and `HardE` run in the same order as RuVoice:
  replacements → normalizer → stress → hard `е`.
- `Marks`/`SentenceType` run per sentence: exclamation/question focus markers,
  focus mask, and model `type_ids` are passed to `tts_mel`.
- Final Stress pipeline: `modelEnd` → `stretchShort` → `clusterOnset` →
  `forModel` → `HardE`, matching RuVoice for the `kseniya` voice.
