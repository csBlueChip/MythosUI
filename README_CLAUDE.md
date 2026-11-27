<img src="MythosUI-icon-512.png" width="128" alt="MythosUI">

# MythosUI 0.2.26 – USB / BLE serial terminal for the wavedemo board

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
- `app/build/outputs/apk/debug/MythosUI-0.2.x-debug.apk`: for development. WebView debugging (`chrome://inspect`) and logging (`adb logcat -s MythosUI`) are on.
- `app/build/outputs/apk/release/MythosUI-0.2.x.apk`: the one to distribute. Debugging and logging are off, the code is shrunk, and it's signed with your key.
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
adb install -r app/build/outputs/apk/release/MythosUI-0.2.x.apk     # or .../debug/MythosUI-0.2.x-debug.apk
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
  - **IP:Port and protocol:** both are remembered. **▾** lists the last 5 devices you connected to.
  - **Raw** (default) is plain TCP, nothing added or removed. Use this with the wavedemo board; the LCD mirror needs it.
  - **Telnet** is the real telnet protocol. `IAC` commands are stripped, every option is refused, and 0xFF is doubled on send. The LCD mirror is always off in this mode, because the board doesn't double 0xFF in frames.
  - **Lost link:** retries every 2 s. A board that lost power is noticed on the next send.
  - **Telnet KeepAlive** (⚙, default off):
    - **On:** a permanent "MythosUI connected" notification keeps the link alive while the phone is locked or the app is in the background. If the link stays down for 5 minutes while the app is in the background (e.g. the board is off), the connection is closed and the notification goes; it reconnects when you return to the app.
    - **Off:** leaving the app closes the link cleanly, so the board sees the disconnect, and it reconnects when you come back.
  - **Firewall apps:** a firewall or VPN app such as Rethink must allow MythosUI, or every connection is reset after a few seconds.
- **⚙ (settings):** font, font size, line spacing, mirror, KeepAlive and Keep Screen On switches, received line-end, send line-end, [Clear Permissions], [Disconnect] (asks first; grey when not connected) and [OK].
  - **[Clear Permissions]:** on Android 13+ it revokes MythosUI's runtime permissions and restarts the app. On older versions it opens MythosUI's page in Android's settings, where you remove them yourself. USB "always open" choices are under "Open by default" in that page.
  - **Text is UTF-8 in both directions.**
  - **Fonts:** Cascadia Mono (default) and DejaVu Sans Mono are bundled. Cascadia draws box, block, braille and legacy-computing characters at exactly the ASCII width, the same as the web UI on Windows. DejaVu fills in the arrows Cascadia lacks.
  - **Line spacing:** use `1.0 (art)` for drawings (vertical lines join) and `1.35 (text)` for reading.
  - **Received line end:** the sequence that ends a line (LF, CR or CR LF; default LF). Any other CR or LF is dropped.
- **LCD mirror** (needs the board firmware with serial/BLE mirroring): the box at the top right shows the board's screen.
  - **Size:** it keeps its scale when the board rotates. A landscape picture wider than the screen is reduced to fit.
  - **Roll:** the box is titled MIRROR. `^` / `v` rolls it up or down. Rolled up, nothing is sent. The bottom-left corner resizes it, and the frame takes the board's LED colour.
  - **Settings:** "LCD mirror USB" (default on), "LCD mirror BLE" (default off) and "LCD mirror telnet" (default on, Raw mode only), as on/off switches. BLE is slow: a full screen takes seconds.
  - **How it works:** the app asks for frames with `<<SCR ON>>`. Frames arrive as `0x1F 'M' len16 payload` between text messages.
- **Log messages:** `<<connect:usb:/dev/bus/usb/…>>`, `<<connect:ble:NAME>>`, `<<connect:tcp:HOST:PORT>>` (Raw) or `<<connect:telnet:HOST:PORT>>` (Telnet), and the matching `<<disconnect:…>>`.
  - Settings and history are stored on the phone.
- **History** (`^` button, Up/Down keys): a repeated line moves to the end instead of being stored twice. The comparison is case-sensitive. A line starting with a space is sent but not remembered.
- **On connect,** the app silently queries the history length (`NV GET web.hist`, default 50) and the name. The name is the first line of `/sys/uiname.txt`, else `NV GET web.name`, else "wavedemo".
- **`FILES` (disk mode):** the serial port disappears while the board is a USB drive. The app waits and reconnects when the board reboots.
- **USB control lines:** DTR and RTS are never touched, because they reset the ESP32-S3.

## Licence

MIT, see `LICENSE`. The bundled fonts keep their own licences (`app/src/main/assets/fonts/`).

## Wishlist

Ideas for later are in `WISHLIST.txt`.

## Permissions

`PERMISSIONS.txt` lists every permission: whether it's required or optional, when Android asks for it, and why.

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
