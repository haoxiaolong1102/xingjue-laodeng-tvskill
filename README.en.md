# Xingjue Laodeng TV Skill · A quieter Android TV home screen

[简体中文](README.md) · **English** · [Heliu](https://heliuai.com/en?utm_source=github&utm_medium=readme&utm_campaign=tv_skill) · [TV guide on Heliu](https://heliuai.com/en/toolkit/tv-skill?utm_source=github&utm_medium=readme&utm_campaign=tv_skill)

Set up a clock, a wallpaper and shortcuts you can reach with a remote. When the TV starts playing a video while idle, or a player loses its library after an update, use the Codex skill to investigate the device before changing it.

| Goal | Start here | What you need |
| --- | --- | --- |
| Try a launcher and two open films offline | [Installer v1.1.0](https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill/releases/tag/v1.1.0) | ARM TV running Android 9 or later, USB drive and remote |
| Diagnose idle playback and Home button behavior | [Codex skill](SKILL.md) | A computer, Python 3.10+, ADB and permission to debug your TV |
| Update players and preserve your settings | [December maintenance notes](updates/2026-12-20.md) | Check the firmware and back up the current configuration first |

**The installer and the skill have separate releases.** The APK remains at v1.1.0. The December update covers the glass dock, player upgrades and bridge source code. Those changes are not bundled in the older APK. The detailed maintenance references are in Chinese.

## Install from a USB drive

1. Confirm the TV runs Android 9+ on ARM. Read the [setup guide](https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill/releases/download/v1.1.0/Xingjue-TVSkill-Setup-1.1.0-guide.txt) and check the file against the [release checksums](https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill/releases/tag/v1.1.0).
2. Copy the [Android TV APK, 159.2 MiB](https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill/releases/download/v1.1.0/Xingjue-TVSkill-Setup-1.1.0.apk) onto the drive. Insert it into the TV, open the APK in the TV's file manager and follow the on-screen prompts.
3. Open **星爵老灯tvskill** and choose the Tigris clock launcher or the Marco Open Films collection. Try *Big Buck Bunny* or *Tears of Steel* offline to check picture, audio and remote control navigation. These two films need no external server.

Launcher defaults and advertising controls depend on the TV firmware. The installer and offline playback were tested in an Android TV 12 emulator. See the [installer source](tools/android-tv-installer/), [Marco Open Films source under GPL-3.0](https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill/releases/download/v1.1.0/Marco-Open-Films-TVSkill-1.1.0-source.zip) and [film credits and licenses](https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill/releases/download/v1.1.0/OPEN-FILMS-LICENSES.txt).

## Use the Codex skill for maintenance

Use Git, a skills-enabled Codex environment, Python 3.10+ and `adb` from [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools). Use only your own or an explicitly authorized TV on a trusted network. Approve debugging on the TV and confirm the intended device with `adb devices -l`. Keep ADB off the public internet.

```sh
TV_SKILL_DIR="${CODEX_HOME:-$HOME/.codex}/skills/xingjue-laodeng-tvskill"
git clone https://github.com/haoxiaolong1102/xingjue-laodeng-tvskill.git "$TV_SKILL_DIR" &&
  python3 "$TV_SKILL_DIR/scripts/welcome.py"
```

Start a session that can discover the skill. Try a diagnostic request first.

> Use `$xingjue-laodeng-tvskill` to investigate why a video starts when my TV is idle. Start with a read-only report. Preserve voice control, casting, HDMI, installed apps and the factory launcher. Show me a reversible plan and wait for approval before changes.

For updates, review your local changes and use `git pull --ff-only` in the existing directory. If migrating from `xiaomi-tv-skill`, preserve local edits and `state/`, rename the skill folder, and point the Git remote at this repository. Avoid installing two copies.

### Take a baseline

From the repository root, replace the placeholder with the exact serial from your authorized device list.

```sh
TV_SERIAL='replace-with-your-device-serial'
python3 scripts/tv_snapshot.py --serial "$TV_SERIAL" --output state/before.json
```

Keep the output local. Snapshots, screenshots and logs may contain account details, network names, device identifiers and viewing history. Never publish raw device records.

| Script | Purpose |
| --- | --- |
| `tv_snapshot.py` | Record a read-only baseline of settings, foreground apps and memory. |
| `tv_settings.py` | Plan and restore changes to supported settings, checking conflicts. |
| `tv_idle_verify.py` | Observe idle behavior without sending fake remote input. |
| `tv_ui_capture.py` | Capture fresh UI state for comparison. |
| `tv_dpad_config.py` | Back up a supported debuggable DpadTV build and manage its server address. |

See [the full workflow and rollback notes](SKILL.md). Check your firmware before applying any example. When troubleshooting playback, use only sources you have the right to access. [Marco setup](references/marco-movie-tv.md) · [LibreTV and DpadTV diagnostics](references/libretv-repair.md) · [Optional TV-local bridge](tools/libretv-bridge/)

## What has been checked

The [November](updates/2026-11-19.md) and [December](updates/2026-12-20.md) notes cover a Redmi A50 2025 running Android 9. The December check used DpadTV 1.3.1, Marco Movie TV 0.7.23 and Tigris 2.0.30. Bridge v1.4 was checked after a TV reboot, v1.5 after a cold app launch. These observations apply to that setup. Other firmware can behave differently, and in-app ads may still appear. Changing an idle timer can also disable the automatic photo frame.

## License and feedback

[MIT](LICENSE) covers the original guides, scripts, installer and local bridge. [Tigris](https://github.com/lesnolie/Tigris), [Marco Movie](https://github.com/Pilipala9919/MarcoMovie), [LibreTV](https://github.com/LibreSpark/LibreTV) and [DpadTV](https://github.com/AresCNZJ/DpadTV) have their own licenses.

Share your TV model, firmware and observations in the [Heliu community](https://heliuai.com/en/community?utm_source=github&utm_medium=readme&utm_campaign=tv_skill). Omit serial numbers, credentials and private URLs. GitHub downloads are public. Downloads from the [Heliu toolkit](https://heliuai.com/en/toolkit?utm_source=github&utm_medium=readme&utm_campaign=tv_skill) require sign-in.
