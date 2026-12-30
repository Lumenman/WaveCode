# WaveCode

*[Русская версия](README.ru.md)*

Sound on paper. WaveCode turns a sound into a picture; print it, photograph it with the same app, and hear the sound again.

![A printed code](docs/code.png)

| Reading | Landscape |
|---|---|
| <img src="docs/portrait.png" width="260"> | <img src="docs/landscape.png" width="560"> |

## Install

Download the APK from [Releases](../../releases) and open it on the phone. Android will ask to allow installing from this source. Android 10 or newer.

The app has no internet access and no ads. It asks for one permission, the microphone, and only when you start recording.

## Use

- **Make a code.** The red circle records a sound, the folder opens a sound file. A sheet holds up to 30 seconds of sound. The picture is saved to `Pictures/WaveCode`.
- **Settings.** The gear to the left of "?" sets how much sound goes on a sheet (10, 15, 20 or 30 seconds) and allows it to continue on next sheets, up to 3 minutes.
- **Print.** Fit to the page, one picture per sheet. Do not cut off the thick bars or the squares under the code. Both laser and inkjet printers will do.
- **Read.** Lay the sheet flat, in good light, and tap the camera. Photograph the whole code.
- **Several parts.** Photograph each one, then tap the folder and select all the pictures at once. They play in the order of their file names.
- **Save.** The floppy disk writes what you hear to one WAV file in `Music/WaveCode`.

A picture can also be opened without printing. Use the original file: a copy compressed by a messenger sounds worse.

## What to expect

Speech stays intelligible and music recognisable, but this is not a lossless format: the sound is mono, and paper, printer and camera add their own noise. So far the app has been tested on one phone (Android 13), with one laser and one inkjet printer. Reports from other devices are welcome.

## How it works

The picture is a spectrogram: time runs from left to right, pitch from bottom to top, darker is louder. It has 600 rows, 75 per octave, starting at 65.4 Hz.

- The thick bars show where the code is in the photo.
- The four dashed lines straighten the picture: the line itself gives the pitch, its gaps give the time.
- The grey squares are samples of the printed grey; the black one tells the app where the bottom is.

Only loudness is stored on paper. The phases of the sound are rebuilt from spectral peaks and refined with the fast Griffin-Lim algorithm.

## Build

JDK 17 or newer and Android SDK 37:

```
./gradlew :core:test :app:assembleRelease
```

- `core` - the algorithm in plain Kotlin, no Android.
- `app` - the Android app.
- `tools/ppcode.py` - the same algorithm in Python (NumPy, SciPy, Pillow), for experiments on a computer.

Comments in the code are in Russian.

## Licence

[GPL-3.0](LICENSE)
