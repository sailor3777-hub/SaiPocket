# SaiPocket

A light Android sibling of SaiHarness: an agent for an OpenAI-compatible server (LM Studio and the like) with files and a shell on the phone.
Android 11 or newer.

- `core/`: the agent in pure Kotlin (agent loop, tool router, LLM client, files, shell jobs, chats). Tested on the PC.
- `app/`: the Android part (Compose interface, foreground service, encrypted keys).

## Build

The tools live in `E:\Android` (JDK, Gradle, Android SDK), nothing is in PATH:

```powershell
$env:JAVA_HOME='E:\Android\jdk'; $env:GRADLE_USER_HOME='E:\Android\gradle-home'
E:\Android\gradle\bin\gradle.bat -p E:\Claude\SaiPocket :core:test :app:testDebugUnitTest :app:assembleRelease
```

The APK is `app/build/outputs/apk/release/app-release.apk`. It is signed with the debug key of this PC (`%USERPROFILE%\.android\debug.keystore`):
an update installs over the old version only when it is signed with the same key. `AppTest` saves pictures of the pages to `app/build/shots`.

## Rules of the tools

Reading and `web_search` run without asking; `fs_write`, `fs_replace`, `shell_run` and `shell_stop` ask every time. `web_read` opens an address
on its own only when the user wrote it or the search found it, any other address asks (it could carry data away); private networks are closed to it. File tools cannot open the app's own data.
Without the "all files" access the agent works in its own folder, which Android deletes together with the app.

## Attachments and search

Files added with + are copied to `attachments/` in the workspace; pictures are re-encoded to at most 1280 px without metadata and go to the model with the
message (the last two messages with pictures, older ones are only mentioned). `fs_read` gives PDF and
Word (.docx) as text; a scanned PDF has no text to give. Excel and the old .doc are not supported.

Search needs the user's own SearXNG with `json` in `search.formats` of its `settings.yml`. For an instance behind Cloudflare Access, Setup takes a
service token (sent as `CF-Access-Client-Id` and `CF-Access-Client-Secret`).