<img src="MythosUI-icon-512.png" width="128" alt="MythosUI">

# MythosUI 0.9.16 – USB / BLE serial terminal for the wavedemo board

The wavedemo web terminal, running in a WebView. Kotlin moves the bytes:
- **Telnet:** plain TCP (Raw) or the telnet protocol.
- **USB:** CDC-ACM, including the ESP32-S3's native USB, plus CP210x, CH34x and FTDI.
- **BLE:** the Nordic UART Service, as provided by NimBLE.

## 1. Set up the environment (Linux, one-off)

```bash
# Fedora: sudo dnf install java-17-openjdk-devel
sudo apt install unzip curl
sudo apt install openjdk-17-jdk || sudo apt install openjdk-21-jdk   # Debian Trixie only has 21

# Android command-line SDK (~1 GB once installed)
mkdir -p ~/sdk/cmdline-tools && cd ~/sdk/cmdline-tools
# Resolve the current stable build from Google's SDK repository index (the same index sdkmanager uses)
ZIP=$(curl -fsSL https://dl.google.com/android/repository/repository2-3.xml | tr -d '\n' \
  | command grep -o 'path="cmdline-tools;latest".*' | command grep -o 'commandlinetools-linux-[0-9]*_latest\.zip' | head -1)
echo "Downloading $ZIP"
curl -fLO "https://dl.google.com/android/repository/$ZIP"
unzip -q "$ZIP" && mv cmdline-tools latest && rm "$ZIP"

# Environment variables (add these to ~/.bashrc so they persist)
export ANDROID_HOME=~/sdk
export PATH="$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools"

# SDK packages and licences
yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"
```

## 2. Compile the app

```bash
cd MythosUI
./build.sh
```
Every build produces two APKs:
- `app/build/outputs/apk/debug/MythosUI-<version>-debug.apk`: for development. WebView debugging (`chrome://inspect`) and logging (`adb logcat -s MythosUI`) are on.
- `app/build/outputs/apk/release/MythosUI-<version>.apk`: the one to distribute. Debugging and logging are off, the code is shrunk, and it's signed with your key.
  - The release is skipped if no key is set up: see **SIGNING.txt** (make the key once, store it in a password manager, restore it).
  - A release without the key is refused rather than built unsigned.

Build integrity:
- `build.sh` refuses to run if the Gradle wrapper jar isn't the official one (SHA-256 check).
- Gradle checks the downloaded Gradle distribution against its SHA-256.
- Every library and plugin is checked against `gradle/verification-metadata.xml`.
  - A tampered download stops the build.
  - The file covers building on Linux. On Windows or macOS, regenerate it once (command below), because Android's `aapt2` tool comes in a different build per OS.
  - After deliberately changing a dependency, regenerate the file with `./gradlew --write-verification-metadata sha256 assembleDebug assembleRelease`.

## 3. Set up the phone (one-off)

### 3a. USB permissions on the PC

Linux only lets your user open the phone's USB device if a udev rule grants access.

1. Plug the phone in and note its vendor ID, the 4 hex digits before the colon:
   ```bash
   lsusb      # e.g. "ID 18d1:4ee7 Google Inc." -> vendor ID is 18d1
   ```
2. Add a udev rule for that vendor, replacing `18d1` if yours differs. This appends to the file only if the rule isn't already present, so existing rules are never overwritten:
   ```bash
   RULE='SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", MODE="0660", GROUP="plugdev"'
   RULES=/etc/udev/rules.d/51-android.rules
   sudo grep -qxF "$RULE" "$RULES" 2>/dev/null \
     || echo "$RULE" | sudo tee -a "$RULES" >/dev/null
   cat "$RULES"      # check: your rule is present, other lines untouched
   sudo udevadm control --reload-rules && sudo udevadm trigger
   ```
3. Add your user to `plugdev`, then **log out and back in**:
   ```bash
   sudo usermod -aG plugdev "$USER"
   ```
4. Verify:
   ```bash
   groups                        # must list plugdev
   ls -l /dev/bus/usb/*/* | grep plugdev   # the phone's node must appear
   ```

### 3b. Phone settings

1. Go to **Settings → About phone** and tap **Build number** 7 times to unlock Developer options.
2. Go to **Settings → System → Developer options** and enable **USB debugging**. The menu location varies by brand.
3. Plug the phone in via USB. On the phone, accept the **"Allow USB debugging?"** prompt. Tick "Always allow".
4. Check the connection with `adb devices`. The phone should be listed as `device`.
   - If it shows `unauthorized`, re-plug the phone and accept the prompt.
   - If it shows `no permissions`, redo the checks in 3a, re-plug the phone, then run `adb kill-server; adb devices`.

Wireless option (Android 11+): enable **Wireless debugging** and tap **Pair with code**. Then run
`adb pair IP:PAIRPORT`, followed by `adb connect IP:PORT`.

## 4. Put the app on the phone / update it

MythosUI replaces the earlier WaveTerm test builds, which are a separate app to Android. To remove one: `adb uninstall com.example.waveterm`.

```bash
adb install -r app/build/outputs/apk/release/MythosUI-<version>.apk     # or .../debug/MythosUI-<version>-debug.apk
```
- The debug and release APKs are signed with different keys. To switch between them, uninstall first: `adb uninstall com.cyborgsystems.bluechip.mythosui`.
- The `-r` flag keeps your history and settings when updating.
- To build and install in one step: `./gradlew installDebug` or `./gradlew installRelease`.
- To launch the app from the PC: `adb shell am start -n com.cyborgsystems.bluechip.mythosui/.MainActivity`
- To uninstall: `adb uninstall com.cyborgsystems.bluechip.mythosui`

## 5. Using it

**Connect screen:** pick **USB**, **BLE** or **WiFi** (remembered), then tap **Connect**. Connect only becomes active when there's something to connect to, and turns into **Cancel** while connecting or retrying. The **(i)** button at the top right shows the version and credits.

- **USB:** the status shows "Waiting..." until a serial device is plugged in, then "Device ready".
  - Plugging the board in also offers to open MythosUI and connects by itself. Tick "always" to skip the permission prompt next time.
  - Use a USB-C OTG cable or adapter. After an unplug, the app reconnects when the board is plugged back in.
- **BLE:** if Bluetooth is off, **Enable** turns it on. Only boards with the UART service can be connected.
  - **Previous devices:** your last 3 devices are listed first, and the most recent is selected. A long press on one asks whether to forget it.
  - **Scan:** lists everything nearby as name, then `mac @ rssi dBm`. Boards with the UART service come first, in green; other devices are grey and can't be connected.
  - **Permissions:** the first scan asks for the Bluetooth permission. Android 8–11 asks for location instead, and Location must be switched on.
  - **Lost link:** retries every 2 s. Use **⚙ → Disconnect** to stop.
- **WiFi:** if Wi-Fi is off, **Enable** opens Android's Wi-Fi settings. Otherwise the box shows the status, SSID and gateway (IP/CIDR).
  - **SSID:** Android only reveals it with the location permission. Tap **Enable** to grant it; after two refusals it opens the app's settings instead, and if Location is off it opens the Location settings. **Change** (next to the status) opens Android's Wi-Fi panel.
  - **Protocol, Address, Port:** all remembered. **▾** lists the last 5 addresses as `R:`/`T:`/`W:host:port`; picking one restores the protocol and HTTPS too. Address opens the number keyboard; **abc/123** in the box switches it. Picking Telnet sets port 23, Web 80; **Use HTTPS** (Web only) sets 443.
  - **Web** opens the board's web page in an in-app browser (`WebBrowser.kt`): bound to the Wi-Fi with `bindProcessToNetwork` while open, every request checked against the Wi-Fi's subnet (names resolved on the Wi-Fi), no JS bridge, no file/content access, no autofill; cookies, cache and the pages' storage cleared on close. No address = the gateway. Uploads: Android's file picker. Downloads: Android's "Save as", fetched over the Wi-Fi with the page's cookies (`blob:` downloads aren't supported). Mythos Engine off: a bar of raised keys — ◀ (grey with no previous page), ↻, the address, ✕ (asks "Disconnect?"); Back goes back a page. The bar follows the Engine setting when you return from Settings. Engine on: no bar, and the page follows the terminal's font, size and line spacing through the board pages' UI-size contract (board pages 0.8.14+): after each load and on change the app sets `--ui-size` (terminal size × the terminal WebView's textZoom, which includes the phone's Font size; the browser's own textZoom stays 100), `--ui-font`, `--ui-lh` on `<html>` and fires `resize`; the page scales and re-flows itself. Pages without the contract (SD viewer HTML, card overrides, older firmware) keep their own look. Volume keys change the terminal size and the page follows (served to the page at `/__mythosui/font` on its own origin and added by the app). A floating ⚙ (bottom-right by default; long-press drags it; position kept in `cfg.webgx/webgy`, per session) opens Settings over the page; Settings → Disconnect closes the browser. Engine off: Font, Font Size and Line Spacing are greyed, and the volume keys change the page's text size (textZoom, 10 % steps, 50–300 %, `cfg.webz`, per session; default = the phone's Font size); pinch-zoom works in the browser only. Keep Screen On counts the open browser as connected. Send Local Time is greyed out in Web mode. Back with no page to go back to asks "Disconnect?".
  - **Self-signed certificates:** asked about per address:port — "Allow Self-Signed Certificate?" [No] [Use Once] [Remember], or "Certificate Has Changed!" [Reject] [Use Once] [Update] with [old/new] and yellow ⚠ on changed fields. Remembered certificates (whole DER, private SharedPreferences "certs") are managed in **Settings - Advanced → Certificate Management (N)**: tick / All, Export (.pem via "Save as"), Delete, long-press for details. See HTTPS_TEST.txt.
  - **Raw** (default) is plain TCP, nothing added or removed. Use this with the wavedemo board; the LCD mirror needs it.
  - **Telnet** is the real telnet protocol. `IAC` commands are stripped, every option is refused, and 0xFF is doubled on send. The LCD mirror is always off in this mode, because the board doesn't double 0xFF in frames.
  - **Lost link:** retries every 2 s. A board that lost power is noticed on the next send.
  - **KeepAlive** (WiFi tab, default off):
    - **On:** a permanent "MythosUI connected" notification keeps the link alive while the phone is locked or the app is in the background. If the link stays down for 5 minutes while the app is in the background (e.g. the board is off), the connection is closed and the notification goes; it reconnects when you return to the app.
    - **Off:** leaving the app closes the link cleanly, so the board sees the disconnect, and it reconnects when you come back.
  - **"No internet" Wi-Fi:** when the IP is inside the Wi-Fi's own subnet, the connection is pinned to Wi-Fi, so the board is reachable even while Android uses mobile data for everything else. Hostnames and other addresses use the default network.
  - **Firewall apps:** a firewall or VPN app such as Rethink must allow MythosUI, or every connection is reset after a few seconds.
- **⚙ Settings:**
  - Font, Font Size, Line Spacing.
  - **Mythos Engine** (default on). Off makes MythosUI a plain serial terminal:
    - nothing is sent on connect;
    - every received line is shown as it arrives (including `<<…>>` lines and mirror bytes);
    - no OK/ERR colouring;
    - the mirror and Send Time switches are greyed out;
    - ANSI colours and DEC line drawing still work.
  - **LCD Mirror USB / BLE / Telnet** (default on / off / on).
  - **Send Local Time** (default on): sends `<<TIME n>>` (local time) on every connect. Needs firmware 0.8.4+.
  - **Keep Screen On** (default off): no screen timeout while connected.
  - Bottom buttons: [Disconnect] (asks first; grey when not connected), [Advanced], [OK].
- **Settings - Advanced:** Received Line-end, Send Line-end (both fixed at LF and greyed while the Mythos Engine is on), Shortcut Buttons (below; greyed in Web mode), **High-Speed BLE** (default on: high-priority connection interval and 2M PHY, typically 2–4× faster, at some battery cost; applies from the next BLE connect) and [Clear Permissions].
- **Home Shortcut** (Settings - Advanced, [Create] under Config Backup; active only while connected): a dialog "Create Homescreen Shortcut" with an icon preview (tap: sun only / sun + logo; long-press: reset to orange sun, logo, black), Name (default "MySer", max 24), Sun Hue (slider, absolute hue; the sun's own is 29°) and Background (hex keypad with a fixed "#", or 8 swatches). [Create] shows Android's "Add to home screen?" prompt and makes the current session that shortcut's session; [Update] (only in a shortcut session) saves the current state into it. The snapshot holds the link (USB: any plugged-in serial device; BLE: saved address; WiFi: host, port, Raw/Telnet; Web: host, port, HTTPS — opens the board's page, globe icon), all settings, shortcut buttons, mirror state and mode - not the log. Tapping the icon opens the app like that and connects. Changes in a shortcut session stay in memory (normal settings untouched). Long-pressing the app icon lists the 4 most recent connections, each a snapshot. Shortcuts carry only an ID (`sid` extra); snapshots live in the page's localStorage as `wtsnap:<id>` and are pruned when their shortcut is gone.
- **Shortcut Buttons:** switch them on in Settings - Advanced and choose Shortcut Rows (1–9) and Shortcut Cols (4–9). They appear as low buttons just above the input bar, row 1 nearest it. All 81 keep their content when hidden.
  - **Tap:** sends the button; tap a running repeat to stop it. **Hold, then release:** edit. **Hold and drag:** swap with the nearest button where you let go; letting go away from the grid cancels.
  - **Editor:**
    - Name;
    - Type: Text (literal, with Line-end Default / Insert / None / LF / CR / CR LF) or Hex (with Line-end None / LF / CR / CR LF);
    - **Hex input:** always overwrite. Tap the hex box to open the keypad under it, and tap a digit to move the cursor there. Move the cursor past the last byte and a grey `00` appears; typing makes it real, and it's never saved. Keypad: **ins** inserts `00` before the current byte, **del** removes it, **← / →** move the cursor one digit.
    - Repeat, with Count (0 = forever) and Delay (ms, steps of 10);
    - [Clear] empties the form; [OK] saves it.
  - **Special → Brk:** sends a serial break of the set length (ms, default 250). USB: a real line break. Telnet mode: `IAC BRK`. BLE and Raw TCP have no break, so the log shows `[BRK ignored]`. Brk buttons have no line-end and don't repeat.
  - **Insert:** puts the text into the input box at the cursor instead of sending it.
  - **Hex buttons** send exact bytes, and the log shows them as `$ [41 42 0D]`.
  - **Repeating buttons** have a white dashed border, which moves while they run. While running, the label shows the sends still to come, in orange; an infinite repeat turns orange and counts up instead.
  - **Save / Load** (Config Backup): choose Buttons, Settings or All. Android's file picker then saves or opens a `.cfg` file (readable JSON) anywhere you like, e.g. Downloads or Drive; share it from there. Loading takes only the part you chose and ignores anything it doesn't recognise.
- **Toolbar** (Mythos Engine off only), along the top: Search · Share · Clear | Timestamps · N: · FF · A.
  - **Search:** a search row with ↑ (older) and ↓ (newer); case-insensitive, and all matches are highlighted.
  - **Share:** the whole log, as shown, through Android's share sheet. To share part of it, long-press in the log, select the text, and use Share from Android's own selection menu.
  - **Clear:** asks "clear scrollback?" first.
  - **Timestamps:** an `hh:mm:ss.mmm` prefix on received and sent lines.
  - **N: / 0:** toggles the hex offset column. A long press switches between N: (keeps counting) and 0: (restarts at `0000` for each burst of received data). The offset has 4 digits and wraps.
  - **FF (hex):** shows bytes received while it's on as `0000 48 65 6c … Hel`. A long press opens `[−][n][+]` for the bytes per line (1–64, default 16).
  - **A:** toggles the hex text column. Bytes 0–31 are shown as the character 64 higher (`0x0A` → `J`), in red; bytes 127–255 show as `.`.
- **Android Back:** closes whatever is on top (the shortcut editor cancels, Settings closes with OK). In the terminal it asks "Disconnect?"; on the Connect screen it leaves the app.
- **Holding any −/+ button** (and the hex keypad arrows) repeats it.
- **Volume keys** change the font size while the terminal is showing; with Settings or another screen open, they change the volume as usual.
- **Empty Send** sends just the line-end.
- **Engine indicator:** shown between [Settings] and [Connect]: the sun with the engine on, a D-sub serial port with it off. Tapping it opens Settings.
- **LCD mirror** (needs the board firmware with serial/BLE mirroring): the box at the top right shows the board's screen.
  - **Size:** it keeps its scale when the board rotates. A landscape picture wider than the screen is reduced to fit.
  - **Roll:** the box is titled MIRROR. `^` / `v` rolls it up or down. Rolled up, nothing is sent. The bottom-left corner resizes it, and the frame takes the board's LED colour.
  - **Settings:** "LCD mirror USB" (default on), "LCD mirror BLE" (default off) and "LCD mirror telnet" (default on, Raw mode only), as on/off switches. BLE is slow: a full screen takes seconds.
  - **How it works:** the app asks for frames with `<<SCR ON>>`. Frames arrive as `0x1F 'M' len16 payload` between text messages.
- **Log messages:** `<<connect:usb:/dev/bus/usb/…>>`, `<<connect:ble:NAME>>`, `<<connect:tcp:HOST:PORT>>` (Raw) or `<<connect:telnet:HOST:PORT>>` (Telnet), and the matching `<<disconnect:…>>`.
  - Settings and history are stored on the phone.
- **History** (`^` button, Up/Down keys): a repeated line moves to the end instead of being stored twice. The comparison is case-sensitive. A line starting with a space is sent but not remembered.
- **Command-box hint** (firmware 0.8.3+): after connecting, the app sends `<<HINT ON>>`. The board's `<<HINT text>>` lines then set the input box's placeholder; they never appear in the output.
- **DEC line drawing:** if the board's GFX table is `dec`, its `ESC(0 … ESC(B` line-drawing characters are shown as real box glyphs, in the output and in the hint. Setting `GFX BLE utf8` / `GFX USB utf8` on the board sends Unicode directly instead.
- **Startup order:** the silent queries go first, one at a time (each reply waited for up to 5 s). Only then come `<<SCR ON>>`, `<<HINT ON>>` and `<<TIME n>>`, so no other reply can be mistaken for a query's.
- **On connect,** the app silently queries the history length (`NV GET web.hist`, default 50) and the name. The name is the first line of `/sys/uiname.txt`, else `NV GET web.name`, else "MythosUI".
- **`FILES` (disk mode):** the serial port disappears while the board is a USB drive. The app waits and reconnects when the board reboots.
- **USB control lines:** DTR and RTS are never touched, because they reset the ESP32-S3.

## Licence

MIT, see `LICENSE`. The bundled fonts keep their own licences (`app/src/main/assets/fonts/`).

## Changelog

See `CHANGELOG.txt`.

## Wishlist

Ideas for later are in `WISHLIST.txt`.

## Permissions

`PERMISSIONS.txt` lists every permission: whether it's required or optional, when Android asks for it, and why.

## Privacy

MythosUI contacts nothing but the board you connect to:
- **WebView autofill off:** no form descriptions are sent to `content-autofill.googleapis.com`, and no suggestion pop-ups appear.
- **Safe Browsing off:** no page lookups at Google. The app only shows its own built-in page.
- **Usage metrics off;** form data is never saved.
- **Network security config:** only the system's certificate authorities, never user-installed ones. Plain HTTP is permitted because the board's web page needs it; the terminal page (AssetServer) still blocks every request that isn't its own asset, and the board browser (WebBrowser) blocks everything outside the Wi-Fi's subnet. Telnet is a raw socket and isn't affected.

To check: a firewall such as Rethink should show MythosUI connecting only to your board.

## Security

- **Locked-down page:** the page is served only from the app itself. It can't navigate anywhere or load anything from the network.
- **Debug only:** WebView debugging and logging exist only in the debug APK.
- **Data:** commands typed with a leading space aren't kept in the history.
- **Accepted risks:**
  - Telnet/TCP is unencrypted: use it on trusted networks only.
  - The board's BLE needs no pairing.
  - App data can be included in Android backups.
  - Plugging in any ESP32-S3 offers to open the app.

## Connection log

Debug APK only. Every connect and disconnect, with the reason (`closed by board`, `unplugged`, a GATT status or an error), goes to Android's log:
```bash
adb logcat -s MythosUI
```

## Debugging the UI

Debug APK only. With the phone connected over adb, open `chrome://inspect` in Chrome on the PC and pick the MythosUI WebView. This gives you the console, DOM and network, as for a normal page.

## Where to edit
- UI and terminal behaviour: `app/src/main/assets/index.html`
- USB: `app/src/main/java/com/cyborgsystems/bluechip/mythosui/UsbLink.kt`
- BLE: `app/src/main/java/com/cyborgsystems/bluechip/mythosui/BleLink.kt`
- Glue, permissions and the JS bridge: `MainActivity.kt`
- USB auto-open filter (303A:1001): `app/src/main/res/xml/usb_filter.xml`
- **(i) screen:** credits and the GitHub mark; tapping it calls `Native.openGithub()`, which opens the fixed `GITHUB_URL` (MainActivity) in the browser. The page cannot pass an address.
