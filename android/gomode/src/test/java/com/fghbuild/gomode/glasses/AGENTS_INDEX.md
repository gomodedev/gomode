# Glasses unit tests: Even G2 and Halo, owner, transcript, voice image, logo, head gestures, notifications

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `AnimatedWebp.kt`: Writes an animated lossless WebP from frames that Bitmap.compress encodes, since Android encodes only still WebP.
- `EvenG2GlassesTest.kt`: Tests EvenG2Glasses against fake G2 firmware: the display each firmware gets, and the GlassesException each close cause becomes.
- `GlassesAnimationCaptureTest.kt`: Records Go Mode's glasses animations on fake Faceclaw Even G2 glasses as animated WebP in build/glasses-animations.
- `GlassesCompanionTest.kt`: Tests the glasses' companion association: asked on connect, waking the owner for the saved glasses only, and removal.
- `GlassesDisplayTest.kt`: Tests fitImage: an image larger than the display shrinks to fit with its aspect ratio; one that fits stays as it is.
- `GlassesLogoTest.kt`: Tests the logo's frames: the greeting's ring over the name or typed text, the farewell's collapse or erasure.
- `GlassesNotificationsTest.kt`: Tests phone notifications on fake glasses: what shows, when, in which order, above what, how, and the setting.
- `GlassesOwnerTest.kt`: Tests the app-scoped glasses owner against fake Halo and Even G2 transports: connect, reconnect, failures, switching.
- `GlassesRecordingTest.kt`: Recordings of a glasses microphone: a WAV file of the requested length, or of what came before the audio stopped.
- `GlassesServiceTest.kt`: Tests that the glasses foreground service runs while a link runs, and its notification's Talk and Disconnect.
- `GlassesTranscriptTest.kt`: Tests glasses transcript lines, held tool content, its scrolled screens and server inputs, frames, and clearing.
- `GlassesVoiceImageTest.kt`: Tests the voice image on Halo and Faceclaw: the status and its wrap, the clock, the conversation's scroll, circles.
- `GlassesVoiceMicrophoneTest.kt`: Tests that voice hears fake Even G2 glasses unless a Bluetooth headset is connected, and the phone after they drop.
- `HaloEmulatorRenderingTest.kt`: Runs Go Mode's Halo app once after a stop in the Brilliant Halo Lua emulator: it draws text and images, and reports presses.
- `HeadGestureDetectorTest.kt`: Tests nods and shakes in readings recorded on a pair and in synthetic ones: glances, drift, debounce.
