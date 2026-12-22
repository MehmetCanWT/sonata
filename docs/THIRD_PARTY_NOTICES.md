# Third-Party Notices

Sonata ships **zero bundled ONNX models**. Ready-to-use `MIT` and `Apache-2.0` ONNX models are downloaded directly from Hugging Face on the user's device (with LFS SHA-256 verification and automatic 24-hour latest-revision updates via `hf-models-state.json`) and executed by ONNX Runtime. Discovery requests go directly from the device to MetaBrainz public APIs with no Sonata backend server.

---

## 1. ONNX Runtime

- **Project**: [microsoft/onnxruntime](https://github.com/microsoft/onnxruntime)
- **Purpose**: Cross-platform ONNX inference engine loaded dynamically at runtime via `ort`
- **License**: MIT License
- **Attribution**: Copyright (c) Microsoft Corporation

```text
MIT License

Copyright (c) Microsoft Corporation

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 2. On-Device ONNX Models (Downloaded from Hugging Face)

The models below are **not** bundled in Sonata installers, packages, or APKs. They are fetched directly from Hugging Face by the client when enabled.

### 2.1 CLAP Audio (`Xenova/clap-htsat-unfused`)

- **ONNX Export**: [Xenova/clap-htsat-unfused](https://huggingface.co/Xenova/clap-htsat-unfused) (`onnx/audio_model_quantized.onnx`)
- **Upstream Model**: [laion/clap-htsat-unfused](https://huggingface.co/laion/clap-htsat-unfused) (LAION-AI / CLAP)
- **Purpose**: On-device 512-dimensional FP16 audio embeddings for Discovery, similarity ranking, and multi-cluster taste profiles
- **Distribution**: Downloaded directly from Hugging Face on the user's device
- **License**: Apache License, Version 2.0 (`Apache-2.0`)

### 2.2 Beat This! `small0` (`jenila-ai/beat-this-small0-onnx`)

- **ONNX Export**: [jenila-ai/beat-this-small0-onnx](https://huggingface.co/jenila-ai/beat-this-small0-onnx)
- **Upstream Model**: [CPJKU/beat_this](https://github.com/CPJKU/beat_this) (`small0`, Institute of Computational Perception, Johannes Kepler University Linz)
- **Purpose**: On-device beat and downbeat tracking for Automix transition alignment
- **Distribution**: Downloaded directly from Hugging Face on the user's device
- **License**: MIT License
- **Upstream Training Data Note**: Code and pretrained weights are published under the MIT License. Upstream authors note that portions of the training audio come from copyrighted or limited Creative Commons datasets and leave assessment of legal implications for derived models to users.

### 2.3 Silero VAD (`onnx-community/silero-vad`)

- **ONNX Export**: [onnx-community/silero-vad](https://huggingface.co/onnx-community/silero-vad) (`onnx/model_int8.onnx`)
- **Upstream Model**: [snakers4/silero-vad](https://github.com/snakers4/silero-vad) (Silero Team)
- **Purpose**: On-device voice/vocal activity detection for Automix transition placement
- **Distribution**: Downloaded directly from Hugging Face on the user's device
- **License**: MIT License

## 3. Discovery & Metadata APIs (MetaBrainz)

- **Services**: [ListenBrainz Labs](https://labs.api.listenbrainz.org/) and [MusicBrainz WS/2](https://musicbrainz.org/doc/MusicBrainz_API) (MetaBrainz Foundation)
- **Purpose**: Serverless music discovery, similarity lookups, metadata enrichment, and fallback cover resolution
- **Data License**: CC0 1.0 Universal (`CC0 1.0`) for core public MusicBrainz / ListenBrainz data
- **Access & Caching**: Direct device-to-API HTTPS requests enforcing a `1 req/s` rate limit with a local TTL cache; zero Sonata proxy or server

## Project license

Sonata is dual-licensed under the [MIT License](../LICENSE-MIT) or the [Apache License, Version 2.0](../LICENSE-APACHE) (`MIT OR Apache-2.0`). Vendored third-party components retain their respective upstream licenses. The MIT license text is reproduced below.

```text
MIT License

Copyright (c) 2026 MehmetCanWT

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
