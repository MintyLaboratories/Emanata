# Licenses and third-party notices

## Emanata

Emanata\
Copyright (C) 2026 Emanata contributors

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the [GNU General Public License](LICENSE) for more details.

Parts of this program come from [ComicReader](https://github.com/infinity6901/ComicReader), Copyright (c) 2026 ComicReader contributors, under the MIT License (see [LICENSE-MIT-upstream](LICENSE-MIT-upstream)).

Contributions are accepted under the same license ([CONTRIBUTING.md](CONTRIBUTING.md)).

## Third-party components

Third-party components, bundled or downloaded, keep their own licenses. The app shows each license and NOTICE text under Settings → About (files in `app/src/main/assets/licenses/`).

| Component | License |
|---|---|
| AndroidX (with AndroidX Browser for Custom Tabs), Material Components for Android | Apache-2.0 |
| Kotlin standard library, kotlinx.coroutines | Apache-2.0 |
| JetBrains Java Annotations, JSpecify, Error Prone annotations, Guava ListenableFuture | Apache-2.0 |
| Apache Commons Compress, IO, Lang, Codec | Apache-2.0 |
| XZ for Java | Public domain |
| SLF4J (`slf4j-api`, `slf4j-nop`) | MIT |
| [jxl-coder](https://github.com/awxkee/jxl-coder) | Apache-2.0 or BSD-3-Clause |
| libjxl, skcms (in jxl-coder) | BSD-3-Clause |
| Highway (in jxl-coder) | Apache-2.0 or BSD-3-Clause |
| Brotli, Little CMS, GIFLIB (in jxl-coder) | MIT |
| libpng with APNG patch (in jxl-coder) | PNG Reference Library License v2 |
| [Eigen](https://gitlab.com/libeigen/eigen) (in jxl-coder) | MPL-2.0 |
| Android NDK cpufeatures (in jxl-coder) | BSD-2-Clause |
| [JP2ForAndroid](https://github.com/ThalesGroup/JP2ForAndroid) | BSD-2-Clause |
| [OpenJPEG](https://github.com/uclouvain/openjpeg) 2.5.4 (in JP2ForAndroid); its license grants no patent rights | BSD-2-Clause |
| [libavif](https://github.com/AOMediaCodec/libavif), with parts of libyuv | BSD-2-Clause (libyuv: BSD-3-Clause) |
| [dav1d](https://code.videolan.org/videolan/dav1d) | BSD-2-Clause |
| [xxHash](https://github.com/Cyan4973/xxHash) | BSD-2-Clause |
| [libspng](https://github.com/randy408/libspng) 0.7.4, with row filters from libpng | BSD-2-Clause; the filters PNG Reference Library License v2 |
| [libdeflate](https://github.com/ebiggers/libdeflate) 1.27 | MIT |
| [libarchive](https://github.com/libarchive/libarchive) (its read core and RAR readers), from branch `emanata` of the fork [MadameMinty/libarchive](https://github.com/MadameMinty/libarchive), which reads solid RAR 4: commit `9eec6bff14cc` (`app/src/main/cpp/LibarchivePin.cmake`) | BSD-2-Clause; parts BSD-3-Clause, Unicode-3.0, CC0, public domain |
| [ncnn](https://github.com/Tencent/ncnn), with parts under zlib and BSD-2-Clause, and ruapu (MIT) | BSD-3-Clause |
| [glslang](https://github.com/KhronosGroup/glslang) (in the ncnn library) | BSD-3-Clause, BSD-2-Clause, MIT, Apache-2.0; parser GPL-3.0 with the Bison exception; preprocessor also NVIDIA's license |
| Rust standard library; crates addr2line, gimli, libc, miniz_oxide, rustc-demangle (in jxl-coder) | MIT or Apache-2.0 |
| Rust crates novtb, pic-scale, pxfm (in jxl-coder) | BSD-3-Clause or Apache-2.0 |
| LLVM libc++abi, libunwind (in jxl-coder); libc++, libc++abi, OpenMP runtime (in the ncnn library) | Apache-2.0 with LLVM Exceptions |
| [AMD FidelityFX Super Resolution 1](https://github.com/GPUOpen-Effects/FidelityFX-FSR): its RCAS sharpening pass, written anew from AMD's reference | MIT |
| [xBRZ](https://sourceforge.net/projects/xbrz/) 1.9 by Zenju, translated to Kotlin and changed (`Xbrz.kt`); it names version 3 of the GPL only, so the app as a whole is distributed under that version | GPL-3.0 |
| [ZXing](https://github.com/zxing/zxing) (`core`) | Apache-2.0 |
| [SMBJ](https://github.com/hierynomus/smbj), ASN-One | Apache-2.0 |
| [Bouncy Castle](https://www.bouncycastle.org/) (`bcprov`) | MIT (Bouncy Castle Licence) |
| [OkHttp](https://github.com/square/okhttp), Okio | Apache-2.0 |
| [MBassador](https://github.com/bennidi/mbassador) | MIT |
| [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) PP-OCRv5 mobile text detector, not bundled: downloaded unchanged the first time a cover needs it, a third party's ncnn conversion from a [pinned Hugging Face repository](https://huggingface.co/qefro/pp-OCRv5-6-ncnn) (Apache-2.0; its weights file is from the [PaddleOCR-ncnn-CPP](https://github.com/Avafly/PaddleOCR-ncnn-CPP) v0.3.0 release archive, MIT, as the repository's manifest states) | Apache-2.0 |
| Material Symbols | Apache-2.0 |
| [Roboto Condensed](https://github.com/googlefonts/roboto-classic) 3.016, the narrow font, unchanged | OFL-1.1 |
| Test pictures of a model import's before and after: cutouts of "Portrait of Pepper" and "In Bloom" by David Revoy ([Pepper&Carrot](https://www.peppercarrot.com/)), scaled down, the second JPEG-compressed | CC BY 4.0 |
| Test picture with dot patterns of a model import's before and after: a cutout of a [water conservation brochure, circa 1985](https://www.flickr.com/photos/seattlemunicipalarchives/44998418715/) by the Seattle Municipal Archives, at its scanned size, in gray | CC BY 2.0 |

Dual-licensed components are used under Apache-2.0.

Debug and bench builds only, not release builds: [LiteRT](https://github.com/google-ai-edge/LiteRT) 2.3.2 (`litert`, `litert-api`, `litert-gpu`; Apache-2.0, with the notices of the components inside it in its packages' `THIRD_PARTY_NOTICE.txt`), a second AI engine the AI check times beside ncnn.

AI models for pages are not bundled: the app downloads the ones you choose, unchanged, from [OpenComic AI's model repository](https://github.com/ollm/opencomic-ai-models) (ncnn models), from [Anime4K's repository](https://github.com/bloc97/Anime4K) at its v4.0.1 release (GLSL shaders) or, for the ncnn conversions made for this app and Helaman's 2xNomosUni compact multijpg, from the [Emanata model repository](https://huggingface.co/MadameMinty/Emanata) (which also holds the conversions' originals and scripts, the Corresponding Source for CuNNy), and lists their authors and licenses under Settings → About.

| Models | Author | License |
|---|---|---|
| [OpenComic AI](https://github.com/ollm/opencomic-ai-training) | Oleguer Llopart Mora | CC BY 4.0 |
| [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) | Xintao Wang; ncnn conversion by Xintao Wang and nihui | BSD-3-Clause; ncnn conversion MIT |
| [waifu2x](https://github.com/nagadomi/waifu2x) | nagadomi; ncnn conversion by nihui | MIT |
| [Helaman's models](https://github.com/Phhofm/models) | Philip Hofmann (Helaman) | CC BY 4.0 |
| [CuNNy](https://github.com/funnyplanter/CuNNy) | funnyplanter; ncnn conversion made for this app | LGPL-3.0-or-later |
| [ArtCNN](https://github.com/Artoriuz/ArtCNN) | João Chrisóstomo (Artoriuz); ncnn conversion made for this app | MIT |
| [waifu2x vgg_7](https://github.com/nagadomi/waifu2x) | nagadomi; ncnn conversion made for this app | MIT |
| [Anime4K](https://github.com/bloc97/Anime4K) | bloc97 | MIT |
