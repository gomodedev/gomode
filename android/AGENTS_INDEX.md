# Android Shell

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `AGENTS.md`: Android Shell
- `car-dial-fixture/src/androidTest/java/com/fghbuild/gomode/cardialfixture/CarDialFixtureDeviceRule.kt`: Refuses physical devices and existing or unknown credentials before the car-dial fixture lifecycle runs.
- `car-dial-fixture/src/androidTest/java/com/fghbuild/gomode/cardialfixture/CarDialFixtureSafetyTest.kt`: Verifies refused devices never enter the car-dial fixture's setup or teardown statements.
- `car-dial-fixture/src/androidTest/java/com/fghbuild/gomode/cardialfixture/CarDialInterceptionTest.kt`: Exercises call redirection through Telecom with a separate app process and controlled phone account.
- `car-dial-fixture/src/androidTest/java/com/fghbuild/gomode/cardialfixture/CarDialLaunchProbeExportTest.kt`: Proves another app cannot start the debug microphone probe; it needs none of the car-dial fixture state.
- `car-dial-fixture/src/androidTest/java/com/fghbuild/gomode/cardialfixture/LocalEmulatorOnly.kt`: Marks emulator variants and platform characterizations that only full local runs execute.
- `car-dial-fixture/src/main/java/com/fghbuild/gomode/cardialfixture/FixtureActivity.kt`: Gives the independent fixture its own foreground app slot before reclaiming Go Mode's cached process, or
- `car-dial-fixture/src/main/java/com/fghbuild/gomode/cardialfixture/FixtureConnectionService.kt`: Records connections delivered by real Android Telecom without placing a network call.
- `car-dial-fixture/src/main/java/com/fghbuild/gomode/cardialfixture/FixtureSpeechRecognitionService.kt`: Keeps platform speech sessions available without downloaded ASR models during browser-tool tests.
- `evenG2/AGENTS_INDEX.md`: Even G2 SDK
- `gomode/AGENTS_INDEX.md`: Go Mode Android App
- `gradle/libs.versions.toml`: Android dependency and plugin versions.
- `halo/AGENTS_INDEX.md`: Halo SDK
