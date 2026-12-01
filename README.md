# Reno USB Camera

Use the OPPO Reno14 5G front or rear camera as a Windows webcam over USB. Choose **Camera · 4K60** for the direct landscape feed, **Camera · 1080p30** for framing controls and effects, or **Green screen · 1080p30** to also replace the background on the phone. All modes use hardware HEVC encoding. The Windows app displays the measured capture rate. It handles video only.

## Connect the phone

1. Install OBS Studio with its virtual camera, 64-bit Python 3.12 with Tk, and Android Platform-Tools. Put `adb.exe` on `PATH`, or use the installed copy from Plugcam.
2. Install the Python libraries with `python -m pip install -r requirements.txt`.
3. Build the Android APK and the Windows launcher using the instructions below. Keep the launcher and APK in the same folder.
4. Enable **USB debugging** on the unlocked phone, then connect it with a USB data cable and approve the PC. Keep **Wireless debugging** off.
5. Close any app using the phone camera. Open `Reno USB Camera.exe` and click **Start camera**. The Windows app installs or updates the Android companion over USB.

## Green screen

1. The Windows app opens with **Green screen · 1080p30** selected. Choose **Windows webcam** or **Direct OBS feed** as the output and click **Start camera**.
2. In **Green screen settings** on Windows or the Green screen panel on Android, pick a green, blue, or custom key color and choose a solid color, photo, GIF, or MP4 as the replacement background. Start the feed before choosing new media from Windows. GIFs and MP4s up to 128 MiB loop on the phone. MP4s dissolve into the opening frame at each repeat and stay muted.
3. Drag **Intensity** to change the range of colors removed. At zero the original picture is visible. **Clean up edge** trims the remaining fringe inward, and **Feather edge** softens the transition around the subject.

The Android and Windows previews show the composited picture. To use Reno’s edge adjustments and remove the replacement background in OBS, select **Background → Solid green** on Android. Add **Filters → Chroma Key** to the Reno camera source in OBS and set **Key Color Type** to **Green**. To do the entire key in OBS, use Reno’s Camera mode with OBS’s Chroma Key filter.

## Preview, crop, and screens

- Set **Lens** to **Front** or **Rear** in the Windows app before starting the feed. Stop the feed to switch lenses.
- In either 1080p30 mode, **Mirror video** flips the camera image left to right. Choose **Original**, **Vivid**, **Soft**, **Warm**, or **Cool** on either device. **Strength** adjusts the selected look, and **Exposure** brightens or darkens the camera independently. These controls apply live to both outputs. The replacement background keeps its own colors.
- Reno saves the last capture mode, lens, previews, crop, framing, filters and green screen settings when you make changes or close the Windows app. A selected photo or loop is stored on the connected phone and restored when the same phone reconnects.

- Set **Frame** on Windows before starting. Choose **Landscape 16:9** for 1920 × 1080, **Portrait 9:16** for 1080 × 1920, or **Square 1:1** for 1080 × 1080 in either 1080p30 mode. Selecting Portrait or Square from the 4K60 mode selects Camera · 1080p30 so the phone can process the framing.
- **Auto upright** follows the phone’s physical orientation in either 1080p30 mode. Choose **Portrait 9:16** for a vertical output. In Auto upright, Portrait fills the frame with a centered crop when the upright source is wider than the output. **Rotate left** and **Rotate right** turn the image manually in 90° steps. Use **Auto upright** to resume automatic rotation. Manual rotation keeps the frame size and may reveal black margins.
- **Edit square crop** is available on both devices in either 1080p30 mode, including Green screen. Drag inside the square to move it or drag a corner to resize it, then select **Apply crop**. **Square 1:1** fills the output with the selection. Landscape and Portrait keep their webcam sizes and center the square inside the frame. Use **Clear crop** to restore the full or automatic image in a rectangular frame. The feed shows the full image while editing, so apply the crop before recording.
- **Show phone preview** and **Show PC preview** control the local views independently. Hiding a preview keeps the video feed running. The previews show the same framing that the camera sends to Windows.
- **Phone screen off** is available on both devices. The phone uses a foreground camera service to keep sending video with the screen off. Press the phone's power button to see its screen again.
- **PC screen off** turns off the laptop display while the app keeps Windows awake for capture. Move the mouse or press a key to see the screen again.
- **Stop camera** on either device ends the session. You can also stop it through Android's camera notification. Closing the Windows app or disconnecting USB ends the feed.

## Windows webcam

Choose **Windows webcam** in Reno USB Camera. When the status shows a live feed, select **OBS Virtual Camera** in your desktop software. In OBS, use a **Video Capture Device** source with **Device Default** capture settings. Leave OBS's own **Start Virtual Camera** control off while Reno USB Camera supplies the frames. Match the OBS recording resolution and frame rate to the selected capture mode.

After switching frame size in Reno, reopen the webcam source in your desktop app so it can request the new size.

This mode publishes NV12 to the DirectShow virtual camera installed by OBS Studio. Windows applications choose which capture sizes and frame rates they accept. The app drops stale video under load to limit delay. The latency shown in this mode measures the time between the phone encoder and the Windows webcam buffer.

## Direct OBS feed

Choose **Direct OBS feed** in Reno USB Camera and click **Copy OBS input**. In OBS, add a **Media Source**, clear **Local File**, and paste `udp://127.0.0.1:48914` into **Input**. Set **Input Format** to `mpegts` and enable hardware decoding if available. Start Reno USB Camera and make the source visible. The UDP address is local to the Windows PC. The phone feed still travels over USB.

This mode passes the original HEVC frames to OBS without decoding and converting them on the Windows side first. The webcam mode is available when an application needs a selectable camera device.

## Build on Windows

Use PowerShell 7. Install Android SDK Platform 36, Android Build-Tools 36.0.0, and JDK 17. Set `ANDROID_HOME` and `JAVA_HOME` to their install folders.

Build the Android app with your own key. `keytool` prompts for a password and certificate details.

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -keystore local-signing.jks `
  -alias reno-usb -keyalg RSA -keysize 2048 -validity 10000
$env:RENO_KEYSTORE_PASSWORD = Read-Host 'Keystore password' -MaskInput
try {
  ./Build-Android.ps1 -KeyStore ./local-signing.jks
} finally {
  Remove-Item Env:RENO_KEYSTORE_PASSWORD
}
./Build-Windows.ps1
```

Open `dist/Reno USB Camera/Reno USB Camera.exe`. The Windows build uses the C# compiler supplied with .NET Framework 4. The launcher uses the installed Python libraries.

From the Git checkout, run `python -m unittest discover -s tests -v` for the Windows checks. `./Test-ChromaGpu.ps1 -KeyStore ./local-signing.jks` tests chroma and framing through the production shader on the connected Android phone. Use the same SDK and signing environment variables as the Android build.

## License

The source is available under GPL-2.0-or-later. The Windows receiver uses the NV12 shared-memory interface from [OBS Studio 32.1.2](https://github.com/obsproject/obs-studio/tree/32.1.2/shared/obs-shared-memory-queue) and [PyAV](https://github.com/PyAV-Org/PyAV) for HEVC decoding and muxing.
