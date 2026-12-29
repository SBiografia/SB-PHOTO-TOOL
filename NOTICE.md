# Third-party notices

This project uses Square's `gifencoder` (Apache-2.0) for GIF89a encoding.
The dependency is used as a small pure-Java encoder; no FFmpeg binaries are bundled.

Offline collage fonts are bundled under the SIL Open Font License 1.1:

- Nanum Gothic and Nanum Myeongjo: NHN Corporation and respective project authors.
- Nanum Pen Script: NHN Corporation and respective project authors.
- Jua: The Jua Project Authors.

The unmodified font files, exact copyright/OFL notices, pinned Google Fonts source URLs,
and SHA-256 digests are in `app/src/main/assets/fonts/` (`sources.json` and each `*-OFL.txt`).
Collage templates, vector decorations, patterns, and preview landscape drawings are authored
in this project. Reference app screenshots and personal photos are not bundled.

Background removal and Pixel Stretch use [U²-Netp](https://github.com/xuebinqin/U-2-Net) by Xuebin Qin
and the U²-Net authors (Apache-2.0). The unmodified [ONNX export distributed by
rembg](https://github.com/danielgatis/rembg/releases/download/v0.0.0/u2netp.onnx)
has SHA-256 `309c8469258dda742793dce0ebea8e6dd393174f89934733ecc8b14c76f4ddd8`.
[ONNX Runtime Android 1.23.2](https://github.com/microsoft/onnxruntime/tree/v1.23.2)
is Copyright (c) Microsoft Corporation, MIT. The model, licenses and runtime
third-party notices are bundled in `app/src/main/assets/segmentation/`.
