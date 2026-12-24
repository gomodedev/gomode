# Smart glasses: Even G2 and Halo displays, gestures, sensors, notifications, voice screen, companion

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `EvenG2Glasses.kt`: Even G2's GlassesDisplay: a stock firmware text container, or the whole panel, images, and buzzer on Faceclaw firmware.
- `GlassesAction.kt`: The shell actions that glasses gestures trigger, and the one map from each model's gestures to them.
- `GlassesBattery.kt`: The batteries connected glasses report: the glasses' and the charging case's level and whether it charges.
- `GlassesCompanion.kt`: The saved glasses' companion device association, through which Android wakes Go Mode when they come back.
- `GlassesCompanionService.kt`: Android binds it when the saved glasses come back; it starts the glasses owner, which reconnects them.
- `GlassesDisplay.kt`: Host-neutral contract for showing text and images on one pair of glasses, its gestures, microphone, and sensors.
- `GlassesImageLayout.kt`: Sizes the images Go Mode draws for glasses: their box and text size, white text, and white icons.
- `GlassesInput.kt`: The glasses input Go Mode lists for the wearer: gestures, head nods and shakes, and system events, with where each came from.
- `GlassesLogo.kt`: Animates the Go Mode logo on glasses: a ring closing on a check, an arc orbiting while voice connects, a collapse.
- `GlassesNotifications.kt`: Shows each new notification of the apps the user does not block on connected glasses, and pins a live one during voice.
- `GlassesOwner.kt`: Owns the one pair of glasses across Activities: scanning, the saved device, auto-connect, reconnection, frames, input.
- `GlassesRecording.kt`: Records a few seconds of a glasses microphone to a WAV file, so the owner can hear whether it is intelligible.
- `GlassesSensors.kt`: The sensors connected glasses report and their latest readings: worn, head, accelerometer, light, and compass.
- `GlassesService.kt`: Foreground service that holds the process while a glasses link runs; its notification offers Talk and Disconnect.
- `GlassesTranscript.kt`: Picks the voice conversation lines and status line that fit on glasses and feeds them while a session runs.
- `GlassesVoiceImage.kt`: Draws the voice screen on glasses that draw images: the conversation above a status row of an icon and its words.
- `GlassesVoiceMicrophone.kt`: Offers the worn glasses' microphone to voice, and reports whether a Bluetooth headset or speaker is connected.
- `GlassesWidget.kt`: Checks a server's gomode://widget against the bounds of widget.go and decodes its icons for the voice image.
- `HaloGlasses.kt`: Halo's GlassesDisplay: Go Mode's Lua app draws text and image pages rasterized on the phone and reports presses.
- `HeadGestures.kt`: Turns glasses motion into head gestures: a nod says yes, a shake says no.
