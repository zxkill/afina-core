# Компоненты и модели

## Код и ресурсы в репозитории

| Компонент | Источник и условия |
|---|---|
| sherpa-onnx для Android | [ai-babai/sherpa-onnx, 411c7c3e](https://github.com/ai-babai/sherpa-onnx/tree/411c7c3e) и [sherpa-onnx 2.0.3](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3). Сборка ARM64 для потокового GigaAM v4. [Apache-2.0](licenses/Sherpa.txt) |
| ONNX Runtime в AAR | [ONNX Runtime](https://github.com/microsoft/onnxruntime). [MIT](licenses/ONNXRuntime.txt) |
| Текстовый слой RuVoice | [RuVoice TTS, kost-t-human](https://github.com/kost-t-human/ruvoice-tts). Адаптированы пакеты, загрузка словарей и вызовы синтеза. [Изменения](source/android/app/src/main/java/dev/afina/core/tts/local/stress/README.md) · [CC BY-NC-SA 4.0](licenses/RuVoice.txt) |
| Названия эмодзи | [Unicode CLDR](https://github.com/unicode-org/cldr). [Unicode License](licenses/CLDR.txt) |

Описание комплектования AAR находится в [third_party/README.md](third_party/README.md). Остальные зависимости объявлены в Gradle.

## Модели при первом запуске

- **GigaAM v4 CTC и RNN-T** — [ai-babai/gigaam-v4-onnx](https://huggingface.co/ai-babai/gigaam-v4-onnx), исходная модель [GigaAM](https://github.com/salute-developers/GigaAM). Условия и attribution указаны в каталогах экспорта.
- **CAM++ и NeMo SpeakerNet** — [публикация sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models), исходные проекты [3D-Speaker](https://github.com/modelscope/3D-Speaker) и [NVIDIA NeMo](https://github.com/NVIDIA/NeMo).
- **Silero VAD v5** — [Silero VAD](https://github.com/snakers4/silero-vad), ONNX-файл из [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models).
- **Silero TTS** — [Silero Team](https://github.com/snakers4/silero-models), файлы движка из [RuVoice 1.1.4](https://github.com/kost-t-human/ruvoice-tts/releases/tag/v1.1.4). Для используемого пакета RuVoice действуют условия [CC BY-NC-SA 4.0](licenses/RuVoice.txt).

Версии, пути и контрольные суммы записаны в [манифесте моделей](source/android/app/src/main/assets/speech-models.json).
