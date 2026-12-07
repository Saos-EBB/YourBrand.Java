# NOTICE

Dieses Repo enthält keinen Code von libvips, FFmpeg, libvpx oder libopus und linkt sie nicht. Das Modul `media` startet sie als **eigene Prozesse** (`vipsthumbnail`, `vipsheader`, `ffmpeg`, `ffprobe`, ohne Shell, siehe `mod-media/.../Proc.java`) und liest nur Dateien und Exit-Codes. Alle rechtlichen Aussagen hier sind nach unserem Verständnis und keine Rechtsberatung.

## libvips (Fotos)

- Lizenz nach unserem Verständnis: LGPL-2.1-or-later. Quelle: https://github.com/libvips/libvips
- Genutzt als Programm (`vipsthumbnail`, `vipsheader`), nicht gelinkt. Die LGPL-Pflichten (Lizenztext, Quelle auf Anfrage, Austauschbarkeit) trägt, wer libvips weitergibt, z. B. ein Container-Image. Das Betriebssystem-Paket erfüllt sie normalerweise.
- Je nach Build zieht libvips weitere Bibliotheken mit eigener Lizenz hinein (z. B. Loader für PDF oder Office-Formate). media nutzt nur die Loader `jpegload`, `pngload`, `webpload`.

## FFmpeg (Audio, Video)

- Lizenz nach unserem Verständnis: LGPL-2.1-or-later, **nur wenn ohne `--enable-gpl` und ohne `--enable-nonfree` gebaut.** Mit `--enable-gpl` (z. B. wegen libx264, libx265) ist das Binary GPL-2.0-or-later (mit `--enable-version3` GPL-3.0), mit `--enable-nonfree` ist es nicht weitergebbar. Quelle: https://ffmpeg.org/legal.html, https://ffmpeg.org/download.html
- media braucht nur libvpx-vp9, libopus und die eingebauten Demuxer/Muxer (kein H.264, kein AAC-Encoder). Ein reines LGPL-Build reicht dafür.
- **Das Paket des Betreibers ist nicht automatisch ein LGPL-Build.** Geprüft: Das Fedora-Paket `ffmpeg-free` 8.1.3 (Entwicklungsmaschine) ist mit `--enable-gpl --enable-version3` gebaut. Die Debian- und Ubuntu-Pakete `ffmpeg` sind nach unserem Kenntnisstand ebenfalls GPL-Builds (u. a. mit libx264), das konnten wir hier **nicht** prüfen. Prüfen auf dem Zielsystem: `ffmpeg -version | tr ' ' '\\n' | grep -E 'enable-(gpl|nonfree|version3)'`. Kein Treffer: LGPL-Build.
- Folgen: Nach unserem Verständnis färbt die Lizenz eines getrennten Prozesses nicht auf den Code dieses Repos ab (Aggregation, kein Linken), das ist aber keine Rechtsberatung und im Zweifel juristisch zu klären. Die GPL-Pflichten (Lizenztext, Quellcode-Angebot) betreffen aber jeden, der das ffmpeg-Binary **weitergibt**, etwa in einem ausgelieferten Container-Image. Wer das vermeiden will, installiert oder baut ein LGPL-Build (`./configure --disable-gpl --disable-nonfree --enable-libvpx --enable-libopus`) und gibt dessen Quelle und Lizenztext mit weiter.
- Wird FFmpeg als Programm gebündelt: LGPL-Text beilegen, Hinweis, dass FFmpeg genutzt wird, Quelle (oder Angebot) der verwendeten Version bereithalten.

## libvpx (VP9) und libopus

- libvpx: BSD-3-Clause plus Patentlizenz ("Additional IP Rights Grant"). Quelle: https://chromium.googlesource.com/webm/libvpx
- libopus: BSD-3-Clause. Quelle: https://opus-codec.org
- **Offen:** ob die Patentlizenz für VP9 für den kommerziellen Betrieb reicht, ist nicht geklärt (siehe `docs/decisions.md`, "Offen: VP9-Patentfrage").

## Plus Jakarta Sans (Schrift)

- Lizenz: SIL Open Font License 1.1, Copyright 2020 The Plus Jakarta Sans Project Authors (https://github.com/tokotype/PlusJakartaSans). Datei: `kernel/src/main/resources/static/kernel/plus-jakarta-sans-latin.woff2`, selbst gehostet (die CSP erlaubt keine externen Schriften). Lizenztext: [`LICENSES/OFL-1.1-PlusJakartaSans.txt`](LICENSES/OFL-1.1-PlusJakartaSans.txt)

## Lucide (Icons)

- Lizenz: ISC, Copyright (c) Lucide Contributors (https://lucide.dev). Die Icon-Pfade in `kernel/src/main/jte/kernel/icon.jte` sind daraus kopiert. Lizenztext: [`LICENSES/ISC-Lucide.txt`](LICENSES/ISC-Lucide.txt)
