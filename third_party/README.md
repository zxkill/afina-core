# sherpa-onnx для GigaAM v4

`sherpa-onnx-gigaam.aar` — ARM64 Android runtime, 10 836 690 байт, без весов. Gradle проверяет его SHA‑256 перед сборкой.

Компоновка берёт `classes.jar` и ARM64 `libonnxruntime.so` из [sherpa-onnx 2.0.3](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3) и `libsherpa-onnx-jni.so` из сборки [ai-babai/sherpa-onnx 411c7c3e](https://github.com/ai-babai/sherpa-onnx/tree/411c7c3e). Нативная библиотека собирается для `arm64-v8a` через Android NDK и CMake с JNI, ONNX Runtime и 16-КБ выравниванием ELF. Оба `.so` находятся в `jni/arm64-v8a/` внутри AAR.

Публичный AAR 2.0.4 проверен на Fold 5. Он не распознаёт тип потокового энкодера `gigaam_v4` и завершает процесс при его загрузке. Заменять текущий runtime следует после проверки потокового RNN-T на устройстве.
