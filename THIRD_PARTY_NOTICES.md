# Third-party notices

PhoneVisual is maintained as a separate project. Its contributors adapted the Android interface and receiver pipeline, added a Windows desktop host and WinUSB integration, and integrated race control and DVR with FPVZasehcka. The receiver and video decoder build on the work credited below. Original copyright and license notices apply to their respective files.

| Component | Used in PhoneVisual | Provenance and license |
|---|---|---|
| fpvDROID | Android UI and native display, analog and HDZero receiver code in Android and Windows | [Auburn/fpvDROID, commit `0ea3d684`](https://github.com/Auburn/fpvDROID/tree/0ea3d684297cd23ed4ebc081fa913f9547f5d89a). GPL-2.0 per the upstream notices. |
| wifi-sdr | RTL8812BU / RTL8822B raw I/Q reception and USB streaming | [snokvist/wifi-sdr](https://github.com/snokvist/wifi-sdr), via the [downstream checkout pinned by fpvDROID](https://github.com/gilankpam/wifi-sdr/tree/6b70d2275b29afbd179b0bceaecba2c1c16db2b4). GPL-2.0-only. The builds also apply fpvDROID and PhoneVisual patches. |
| devourer | Realtek hardware support bundled by wifi-sdr | [snokvist/devourer](https://github.com/snokvist/devourer), pinned through the wifi-sdr snapshot. GPLv2 license text and per-file notices are in the dependency. |
| Kepyur | Windows WebAssembly receiver assets and Android offline HDZero decoder | [Kepyur, commit `43406cd`](https://github.com/gilankpam/kepyur/tree/43406cd0b550ceedfdcd2fff69f796376791c98a). GPL-2.0. The Windows WASM variants have local changes described in [the Windows README](windows/README.md). |
| libusb | USB transport on Android and Windows | [libusb, commit `15a7ebb`](https://github.com/libusb/libusb/tree/15a7ebb4d426c5ce196684347d2b7cafad862626). LGPL-2.1 or later as stated in its source headers. Keep the upstream license and notices with any reused copy. |
| Betaflight OSD font `BTFL_000.bmp` | HDZero flight-controller OSD | [The HDZero Goggle Project](https://github.com/hd-zero/hdzero-goggle), via Kepyur. Copyright © 2022 The HDZero Goggle Project. [MIT license notice](windows/www/osd-font-MIT.txt). |
| libwdi-generated WinUSB binding package | Windows INF and catalog for Archer T3U Plus | [libwdi](https://github.com/pbatard/libwdi). The INF credits Pete Batard and identifies GNU LGPL. The package references the WinUSB driver supplied by Microsoft Windows. |

| SWiF Codec IETF Hackathon project | Vendored in devourer precoder tools | Simplified BSD. See the [license and authors](_research/fpvDROID/third_party/wifi-sdr/external/devourer/tools/precoder/vendor/swif-codec). |
| FPVZasechka | External race timing controller accessed over its local HTTP API | [stasyan1339/FPVZasechka](https://github.com/stasyan1339/FPVZasechka). This integration uses the controller API and requires a separate controller. |


## Source for distributed builds

A release should link to the exact source revision and build instructions for each downloadable binary. For the GPL-covered parts, provide the corresponding sources, local patches and build scripts for the shipped binary, including the shipped WASM variants. Keep the LGPL notices and check the applicable relinking requirements where libusb is linked statically.

For Windows and Android, the source inputs include the pinned upstream and submodule revisions, the PhoneVisual CMake patches and files, and the platform build scripts. The Windows source archive includes prebuilt WASM resources. On its own it does not contain all source inputs for rebuilding those resources. Include the matching Kepyur source and dependencies, together with the local WASM patch scripts, or provide a release-specific source bundle that includes them.

License and copyright texts already packaged with the apps include the [Kepyur GPL text](windows/www/LICENSE-kepyur.txt), the [OSD font MIT notice](windows/www/osd-font-MIT.txt), and the [Android dependency notices](app/src/main/assets/licenses/fpvdroid-notices.md). Retain notices supplied by the dependency sources as well.
