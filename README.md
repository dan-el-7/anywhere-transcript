# Anywhere Transcript

Offline speech-to-text for Android, made to stay on your phone.

Share audio or video from any app, pick a file, or just hit record, and Whisper turns it into text right on the device. No account, no cloud, and it works in airplane mode. On recent Snapdragon phones it runs Whisper Turbo on the NPU, which in my tests transcribes about 7× faster than realtime (Snapdragon 8 Elite).

## Get it

Grab the latest build from [Releases](https://github.com/dan-el-7/anywhere-transcript/releases/latest).

- **Android 8.0 or newer (64-bit ARM):** install `app-release.apk` (or `app-debug.apk`) and allow installs from your browser or file manager when asked. Updates install over the old version and keep your models and history.

On first launch it suggests a model for your phone and starts downloading it. Pick another one if you like.

## Using it

- **Share.** In any app, share an audio or video file and choose **Anywhere Transcript**.
- **Pick a file.** On the **Transcribe** tab, tap **Choose an audio file**.
- **Record.** On the **Record** tab, start talking. Text shows up every few seconds while you speak. When you stop, the whole take is transcribed again with full context.
- **History.** Every transcript is saved there. Search it, copy or share. Deleting one gives you a moment to undo.
- **Models.** Download, switch or delete models. You can also add a Whisper model by URL or import a `.bin` / QNN `.zip` file.

Long files keep going in the background, and you'll get a notification when the transcript is ready.

### Which model?

- **Snapdragon 8 Gen 1 through 8 Elite Gen 5:** the **Whisper Turbo** NPU package for your chip (~2 GB). Best quality and the fastest by far.
  - **Qwen3-ASR** is the other NPU option there (~1.9 GB, 30 languages) and the app's best pick: more accurate than Whisper, at about 4× realtime on the 8 Elite (Whisper Turbo is about 7×).
- **Everything else:** a `q8_0` model for your phone's tier (base for 4 GB of RAM, small for 8 GB, Large-v3 Turbo for 16 GB). These run on the CPU.

Translate to English works with every model once you download the **Translator** in Models
(Qwen3-1.7B on the NPU, ~4 GB, Snapdragon 8 Gen 1 and newer). Without it, only Whisper models translate, and Whisper Turbo does it poorly.

Settings lets you choose the language, translate to English, and pick the compute backend (Auto, QNN, GPU or CPU). If the chosen backend fails to start, it falls back to the CPU on its own.

## If something goes wrong

Plug the phone in with USB debugging on, reproduce the problem, then:

```sh
adb logcat -d -s Transcription QnnWhisper QwenAsr HtpWhisper LiveRecord > anywhere-transcript.log
```

Open an [issue](https://github.com/dan-el-7/anywhere-transcript/issues) with what you did, your phone model, and the log.

## Building

You'll need JDK 17+ (Android Studio's JBR works), Android SDK 36, NDK 30, CMake 3.22.1 and Python 3.

```sh
git clone --depth 1 --branch v1.9.3 https://github.com/ggml-org/whisper.cpp whisper-src
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk (R8-minified)
./gradlew testDebugUnitTest    # unit tests
```

How the engines, the NPU path and the models fit together is in [docs/TECHNICAL.md](docs/TECHNICAL.md). Releases are published by CI: see [docs/RELEASING.md](docs/RELEASING.md).

## Thanks

- [whisper.cpp](https://github.com/ggml-org/whisper.cpp) by Georgi Gerganov and contributors, the CPU/GPU engine and the ggml models.
- [Whisper](https://github.com/openai/whisper) by OpenAI, the model underneath all of it.
- [Qualcomm AI Hub](https://huggingface.co/qualcomm/Whisper-Large-V3-Turbo) for the precompiled Whisper Turbo NPU packages.
- [Qwen3-ASR](https://huggingface.co/Qwen/Qwen3-ASR-0.6B) by the Qwen team (Apache-2.0); the app's NPU builds of it are on [Hugging Face](https://huggingface.co/dan-el-7/qwen3-asr-0.6b-qnn).
- [whisper-htp-android](https://github.com/thedevguy/whisper-htp-android) by thedevguy (MIT), whose native QNN core this app vendors.

Not affiliated with OpenAI, Alibaba/Qwen or Qualcomm.

## License

whisper.cpp is MIT; the Whisper weights on `ggerganov/whisper.cpp` keep their original Apache-2.0/MIT licensing; OpenCL-Headers and the vendored Khronos code are Apache-2.0.
