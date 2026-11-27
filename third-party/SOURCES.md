# Conduit source and licenses

Conduit embeds the Concord proxy core and uses Prism UI and components adapted from FlClash rs. The shared `GPL-3.0.txt` is the license text shipped by Concord, FlClash and Prism UI.

| Component | Source revision | License |
| --- | --- | --- |
| FlClash rs UI | [`56a9cf9f9c3aec4bde3a5b50213233904930fed2`](https://github.com/chen08209/FlClash/tree/56a9cf9f9c3aec4bde3a5b50213233904930fed2) | [GPL-3.0](GPL-3.0.txt) |
| Prism UI 0.1.3 | [`cae9a43572bddb9b20b9350ef7fde3f434a758c7`](https://github.com/chen08209/prism_ui/tree/cae9a43572bddb9b20b9350ef7fde3f434a758c7), the Git submodule revision in FlClash rs above | [GPL-3.0](GPL-3.0.txt) and [upstream notices](prism-ui/NOTICE.txt) |
| SnakeYAML Engine 2.10 | [`snakeyaml-engine-2.10`](https://bitbucket.org/snakeyaml/snakeyaml-engine/src/snakeyaml-engine-2.10/) | [Apache 2.0](snakeyaml-engine/LICENSE.txt) |
| Smali dexlib2 3.0.10 | [Google Maven release](https://maven.google.com/web/index.html#com.android.tools.smali:smali-dexlib2:3.0.10) | [Bundled BSD 3-Clause and third-party notices](smali-dexlib2/LICENSE.txt) |
| FindBugs JSR-305 3.0.2 (Smali dependency) | [Maven release](https://repo.maven.apache.org/maven2/com/google/code/findbugs/jsr305/3.0.2/) | [Apache 2.0](snakeyaml-engine/LICENSE.txt) |

`prism-ui/` includes the Apache 2.0 text for Material Color Utilities and the MIT terms from the adapted Material New Shapes, Super Sliver List and Navigator Resizable source headers. The Ink Sparkle shader retains its 2013 Flutter Authors copyright, under the BSD 3-Clause terms in `prism-ui/flutter.txt`.

The Flutter build also packages the SDK and dependency licenses in `flutter_assets/NOTICES.Z`. The Android app sources, pinned dependencies and build instructions are in this repository and the linked revisions. Distribute the matching source under GPL-3.0 when distributing the APKs.
