# Even G2 SDK

Kotlin/Android client for consumer Even Realities G2 glasses over Bluetooth LE, with no
Even app and no enterprise license. Wire contracts live in the header comments of
`G2Frame`, `G2Auth`, `G2Prelude`, `G2EvenHub`, `G2EvenAi`, `G2Settings`, `G2StockSettings`, `G2Battery`,
`G2Sensors`, `G2Buzzer`, `G2Fade`, `G2CfwStream`, `G2Panel`, `G2Arm`, `G2Microphone`, `G2Onboarding`, and `G2Session`.

## Module

Gradle module `:even-g2-sdk` at `android/evenG2/`, package `com.fghbuild.eveng2`. Keep it
free of Go Mode app types: hosts depend on it, not the reverse.

```
G2Glasses (host API: state, show(text or image), play(tones), set(setting), settings, microphone, sensors, one session per connect, typed close cause)
  └── G2Session (one connection: AUTH both arms, prelude, firmware, page, heartbeat, updates)
      ├── G2Auth, G2Prelude, G2Settings, G2StockSettings, G2EvenHub, G2EvenAi (protobuf messages)  └── G2Frame (packets, CRC)
      ├── Faceclaw firmware: G2Draw (draw calls), G2Buzzer, G2Fade → G2CfwStream (zlib records on SID 0xF0)
      ├── G2MicrophoneStream (copies of both arms' packets dropped) → G2Lc3Decoder (LC3 to PCM)
      └── G2ArmLink per arm ← G2ArmConnector (G2GattConnector on Android, fakes in tests)
G2Scanner → G2Advertising → G2PairCollector → G2Pair
```

## Sources and licensing

Port code only from Apache-2.0, MIT, or GPL-3.0 sources, which Go Mode's AGPL-3.0 can
carry, and record each in [NOTICE](NOTICE) and in the header of the file that carries it.
The enterprise SDK (Apache-2.0) is the source of framing, CRC, AUTH, and Even Hub codecs;
its NOTICE text and [licence](LICENSE-APACHE-2.0) stay beside ours. The even-g2-protocol
Python library (MIT) supplies golden bytes and the order after AUTH. Even Realities'
`@evenrealities/pretext` npm package (MIT) supplies the firmware font's metrics.
Google's liblc3 (Apache-2.0) is the source of the LC3 decoder, which is pure Kotlin so that
JVM tests run it and the app needs no NDK.
`jimrandomh/faceclaw` (GPL-3.0) supplies the custom firmware's settings, stream, draw, and
ring code, the battery and case readings, the sensors, the microphone's packets, and golden bytes; `jimrandomh/g2flash` (GPL-3.0),
the firmware, is their receiver. The [GPL-3.0 text](LICENSE-GPL-3.0) stays beside ours.
`Commute773/g2-kit-unofficial` (MIT) supplies the stock settings' schema, and
`kalanihelekunihi/evenRealities-openCFW` (MIT) their ranges.
Port from the commits that NOTICE names, or move NOTICE to the new commit. The AUTH order
(right, then left), waiting for both arms, keeping spaces where lines wrap, and creating the
page again after an exit event follow faceclaw's behaviour.
`i-soxi/even-g2-protocol` has no license: read it for behaviour only and never copy its code.
Clone sources into a fresh directory and run Python against them only with `python3 -I`.

## Custom firmware

`scripts/g2_cfw.py` builds and flashes the custom firmware of the pinned
[g2flash](https://github.com/jimrandomh/g2flash), which reports `Faceclaw/45`. Each session
reads the settings of the right arm; a `Faceclaw/<n>` revision of 45 or more makes it
`G2Firmware.Faceclaw`, and anything else, or no answer, keeps the stock page. On Faceclaw
firmware the session draws text and images on the whole 640×480 panel through the private
stream; the stock page stays open only to capture input. No pair on custom firmware has run
it yet: its `TODO(hardware)` notes in `G2Session`, `G2Panel`, and `G2EvenHub` list what to
check. Bump `G2Firmware.MIN_FACECLAW_REVISION` when a needed contract arrives in a later
revision, and the g2flash pin in `scripts/g2_cfw.py` with it.

## Hardware questions

No pair was available when this module was written. Each open question that only a
real pair can answer is a `TODO(hardware)` beside the code it would change; resolve them
during the G2 hardware acceptance and delete each TODO with its answer.

## Test strategy

| Layer | Approach |
|-------|----------|
| Framing, AUTH, Even Hub codecs | JVM tests against `contract.json` vectors and Python golden bytes |
| Settings, private stream, draw calls, ring reports | JVM tests against faceclaw's golden bytes and replies built from g2flash's source |
| Stored settings, brightness ramp | JVM tests against bytes written by hand from the schema and g2flash's source |
| LC3 decoding | JVM tests, bit-exact against liblc3's output for its encoding of a synthetic signal by `src/test/c/g2_lc3_fixture.c`; the owner's recording from a pair checks the glasses' own frames |
| Session lifecycle | JVM tests with `FakeG2Firmware` and virtual time |
| `G2GattConnector` callback routing | Robolectric with a GATT shadow whose operations wait for the test's callbacks |
| `G2Scanner` | The app's `GlassesOwnerTest`, through Robolectric's LE scanner |
| Radio behaviour of either | Real pair only; the emulator has no G2 peripheral |

The module's test fixtures hold `FakeG2Firmware`, fake glasses behind fake arm links, for
the SDK's tests and its hosts' unit and instrumented tests. Its `revision` makes it Faceclaw
firmware, which decodes and draws the private stream into presented frames. It uses only the
SDK's public API and its own protobuf, record, and draw-call readers.
