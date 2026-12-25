# Changelog

Release notes shown inside the app, on the update card, as "what changes if I update".

`tools/changelog-json.py` turns this file into the `changelog.json` that the release workflow
attaches to the GitHub release next to the APK and that a server serves next to it, so the format
below is parsed, not just read:

- one `## <versionName> (<versionCode>) - <YYYY-MM-DD>` heading per release, newest first;
- under it a `### en` section, a list of `- ` bullets; a `### <language code>` section for another
  language may follow. The app shows the section of the device's language, else the English one.

Write for the person holding the device: what changed for them, not which class moved. Versions older
than 1.2.7 predate this file.

## 1.15.0 (48) - 2026-12-21

### en
- New package name, `pl.rdest.screenstream`, and a new signing key: this version installs next to
  earlier ones instead of updating them. Uninstall the old app and pair again.
- No server address is built in. The pairing screen always shows the server address field; type the
  address there or scan a pairing QR code.
- The update check uses the paired server only; until the app is paired, the About tab shows no
  update card.
- The Preview tab logs in to the server typed in its address field, which starts with the paired
  server. An unpaired app can log in to watch streams, and the tab shows which server the session is
  on. Streaming, uploads and updates stay with the paired server. Logging in works with the server's
  panel address only, not with another name for it or an IPv6 address, and needs a server version
  that accepts this app's login.
- Release builds connect only to `https://` servers: pairing, login, viewing, uploads, updates and
  WebRTC publishing. An app paired to an `http://` server has to be paired again with an `https://`
  address. The address typed on the pairing screen is saved only after the pairing succeeds. An IPv4
  address is accepted only as four decimal numbers without leading zeros, such as `192.0.2.10`.
- The "Encrypt the stream" setting is removed: the app always publishes over RTSPS, to the RTSPS
  address the server gives, with the media over TCP inside the encrypted connection; low-latency
  mode no longer switches it to UDP. With a server that offers no RTSPS, the RTSP stream does not
  start, from the app or the floating button, and its status says to publish over WebRTC. A plain
  RTSP address (debug options) no longer gets the password when the server asks for Basic
  authentication; the stream stops with "This server requires encryption".
- The app accepts a server (pairing, login, viewing, uploads, updates, WebRTC and RTSPS) only with a
  certificate issued for its name, or for its IP address when the server is given by address. A
  redirect to another server is followed only when that server's certificate also carries the name
  or address the app connected to. RTSPS to an IPv6 address now connects.
- The device token, the RTSP address with its password and the WebRTC publishing password are stored
  encrypted with a key in the Android Keystore. If the key cannot be used, pairing ends with "Could
  not save the pairing on this device" and the app stays unpaired; with an RTSPS address already
  saved, the RTSP status says it cannot be read.
- An update is installed only when it is signed with exactly the same key as the installed app.
- Other apps can no longer start streaming or recording; only the floating button starts them in the
  background.
- The app sends its identification headers (app version, device model, Android version, installation
  ID) to the paired server only; the pairing request no longer carries them.
- Release builds trust only the certificate authorities that come with Android, not ones a user
  installed.
- The app is in English and Polish only: the Polish translation is complete, and 23 translations
  are removed.
- When pairing fails with an unexpected server error, the message shows the HTTP status and the
  server's error code, as the update card does.
- The app is open source under the Apache License 2.0. About, Open-source licences lists the app's
  licence, the ScreenStream licence it is based on, the code, icons and font taken from other
  projects and every library in the app, native ones included, with their licence texts, without an
  internet connection.
- The notifications, their status-bar icons included, and the quick-settings tile show the Rdest
  logo instead of ScreenStream's.

## 1.14.1 (47) - 2026-12-16

### en
- The in-app update works on Android 9 and 10; before, the downloaded file was rejected.
- On Android 9 and 10, versions up to 1.14.0 do not update themselves; 1.14.1 is installed there once by hand.

## 1.14.0 (46) - 2026-12-15

### en
- With "Debug options" off, the app always streams over RTSP and sets the picture itself: a long side up to 1280 px for the screen, up to 15 frames per second, bitrate from the resolution.
- The streaming type, "Video settings", "Client settings" and the encoder and bitrate in "Audio settings" show only with "Debug options" on. Values saved earlier come back when they are turned on.
- If you streamed over WebRTC with "Debug options" off, you now stream over RTSP, with the microphone as set for RTSP.
- "Debug options" cannot be switched while streaming or recording.

## 1.13.0 (45) - 2026-12-15

### en
- The "Preview" tab has a "Streams / Views" switch. "Views" lists your views and, under "Shared", the views others share with you.
- Views can be created ("New view"), changed ("Edit") and deleted ("Delete") in the app. A change covers the name, the streams and their order.
- Creating and changing a view takes two steps: choosing the streams, then their order.
- The stream lists in "Preview" and in the view editor can be filtered: search by name, team, "Online only".
- A view opens as a grid of live streams, in pages: 4 tiles per page on a phone, 9 on a tablet.
- Tiles beyond what the device can play at once show "Paused" and start when tapped.
- Tapping a playing tile enlarges it to the whole screen; tapping again returns to the grid. The enlarged tile has a "Window" button.
- On a phone in landscape the grid takes the whole screen.
- Sound plays from one tile at a time. Turning on a tile's sound mutes the preview window, and the window's sound mutes the tile.
- Sharing a view with teams and its public link stay in the panel.

## 1.12.2 (44) - 2026-12-14

### en
- When the recording file can be saved, a screen rotation no longer interrupts the recording and stopping no longer ends with "Could not write the recording file".
- After you stop recording, the floating record button stays red and the notification stays until the file is saved.
- Until the file is saved, the button on the "Recording" card reads "Abandon saving".

## 1.12.1 (43) - 2026-12-10

### en
- A recording without sound (microphone muted or unavailable) shows a crossed-out microphone on the floating record button, and the "Recording" card reads "No sound". While streaming, the notification reads it too.
- A deleted recording folder, or one the app lost access to, has its own message, "Recording folder unavailable", with a "Choose folder" button next to it on the "Recording" card. Once the folder is back, Settings show its name again. A file that cannot be written has its own message, "Could not write the recording file".
- The stream preview window, if its place was never changed, opens over the grabber's full screen in the bottom-left corner, clear of its buttons, and moves to the top-left corner once the full screen closes.
- The "Preview" tab keeps the list position when you switch to another tab.

## 1.12.0 (42) - 2026-12-09

### en
- A new "Preview" tab: once you log in with your panel account, it lists the streams you have access to, with their state and why they stopped. Tapping a live stream opens it on full screen.
- You log in on the login page in the browser. Pairing and streaming need no account.
- The preview can move into a floating window over other apps, also while you stream yourself. The window moves and resizes like the grabber's window. Sound is muted by default.
- After a lost connection the preview reconnects by itself. When the stream you watch stops, the reason is shown, and the picture returns once it resumes.
- The preview does not play streams sent in H.265.
- The grabber window opens where it was left, also after returning from full screen.

## 1.11.0 (41) - 2026-12-08

### en
- For usage statistics the app sends the server its version, the Android version, the phone model and a random ID of this installation, and during a stream also the picture source (screen or USB grabber) and whether you are recording on the phone. The ID is random and is not derived from the phone or an account; once paired, the server links it to the stream. Clearing the app's data or reinstalling it creates a new one.

## 1.10.0 (40) - 2026-12-08

### en
- On the Stream tab, in the pairing card, the "Recording on the server" switch turns server recording of the stream on and off. It is the same switch as in the panel; a change takes effect at once, also during a stream.
- When someone else (in the panel, for example) turns server recording on or off during a stream, the phone shows a silent notification, and the floating stream button carries a red dot while the server is recording.
- A new "Recordings" screen (from the "Recording" card and from Settings): the files in the recording folder with date, length, size and upload state. Upload one file or the selected ones; an upload can be cancelled and retried.
- Settings, "Recording" section, "Recording upload": Manual (default), Automatic, Wi-Fi only, or Automatic, any network. In the automatic modes every finished file is queued; automatic uploads wait while a stream runs.
- Uploads run in the background and resume after an interruption from where the server left off. An uploaded recording appears in the panel's list of the stream's recordings, marked as coming from the app.
- Upload progress is in a notification with a "Cancel" button. Recordings that could not be sent are gathered in one notification; the reason for each is on the "Recordings" screen.

## 1.9.0 (39) - 2026-12-07

### en
- Recording on the phone in full quality: the screen or the USB grabber's picture at full resolution,
  whatever the connection is like. Recording also works without a stream and without a network. The stream
  and the recording are started and stopped separately, and stopping the stream does not interrupt the
  recording.
- Choose the folder for recordings in Settings, under "Recording" ("Recording folder"). Without a folder,
  recording does not start. A folder that cannot take video files (some cloud drives, for example) is
  refused with a message.
- Recordings are named RdestStream_YYYYMMDD_HHMMSS.mp4, and a new file starts every 10 minutes. A file
  still being written ends in .mp4.part. Sound comes from the microphone.
- A new floating record button, under the microphone button: grey when nothing is recording, red while
  recording, and yellow when the last recording ended with an error. Turn it on in Settings ("Floating
  record button"), and hide it by dragging it onto the cross. It is independent of the floating stream
  button: each of the two is turned on and off separately.
- The Stream tab has a "Recording" card: start and stop, the recording time, the folder and the last error.
- While recording, the "Recording in progress" notification has a "Stop recording" button. When a
  recording ends with an error (no space left, for example), a notification says why.
- A recording started without access to the microphone is marked "No sound".
- With less than 500 MB of free space, recording does not start, and a running one ends with its file
  closed properly.
- While recording, the video source cannot be changed and an update cannot be installed.
- Recording needs Android 8.0 or newer.

## 1.8.0 (38) - 2026-11-26

### en
- When a stream ends, the app tells the server why right away: stopped with the button, the bubble, the
  tile or the notification, stopped from the panel, screen sharing ended by the system, the USB grabber
  unplugged, or an error. Viewers in the panel, on a public link and in the embedded player see that
  reason instead of a frozen picture. Without a connection the app retries for up to 10 minutes while
  it keeps running.

## 1.7.0 (37) - 2026-11-14

### en
- A live preview of the USB grabber's picture. With a grabber plugged in, the Stream tab has "Preview" (a
  small preview on the tab, hidden until asked for), "Full screen" and "Window" under the source choice. The
  preview does not depend on the selected source: you can also stream the screen while it shows the grabber's
  picture. Starting or stopping the stream does not interrupt the preview.
- "Full screen" shows the picture in landscape, with no system bars and the screen kept on - the phone can
  serve as an FPV screen. A tap on the picture shows the controls for a few seconds: back, "Fit" / "Fill" (the
  whole picture with black bars, or the whole screen covered), "Window", and start and stop of the stream, with
  a coloured status dot like the floating bubble's.
- Floating window: the grabber's picture in a small window over other apps, next to a map for example. Drag it
  to move it, and resize it with the corner handle or with two fingers. A tap on the window shows "Full screen"
  and "Close". The window remembers where it was and how big, and keeps working while the app is in the
  background. It needs the permission to display over other apps.
- When the grabber is unplugged, the preview shows a message, and the picture comes back by itself once it
  is plugged in again.
- The preview in the app lets go of the grabber when you leave the app. A running stream keeps using it.
- A grabber that offers more than 30 frames per second now runs at up to 60 (for example 640x480 at 60
  instead of 30), so the preview is smoother. The stream still uses the frame rate set for the streaming
  mode.
- The Stream tab now scrolls as one piece. The start button stays pinned at the bottom.
- Stopping an RTSP stream from the grabber no longer shows a false "Something went wrong" message.

## 1.6.0 (33) - 2026-11-14

### en
- New video source: a USB grabber. On the Stream tab, under "Video source", pick "USB grabber" instead
  of "Screen" and the stream shows the picture from the plugged-in grabber (for example an analog camera
  through an AV-to-USB adapter) instead of the phone screen. The source can only be changed while no
  stream is running.
- A line under the choice says whether the grabber is connected and ready. The first time, the "Allow"
  button asks for camera and USB access - Android does not hand a grabber to any app without them.
- With the grabber there is no system screen-capture consent, so the floating bubble starts the stream
  without opening the app.
- Plugging the grabber in offers to open the app. Unplugging it during a stream stops the stream and
  shows a message.
- UVC grabbers work. We recommend the grabber from the Rdest shop:
  https://sklep.rdest.io/produkt/grabber-usb-sygnalu-cvbs-no-blue-screen/
  Older EasyCap adapters (STK1160, UTV007, EM2860) are not supported.
- In Settings, "USB grabber resolution" lets you pick the size of the grabber's picture or keep "Automatic".
  The list shows the resolutions of the connected grabber, and a change applies from the next stream start.

## 1.5.1 (31) - 2026-09-24

### en
- The QR scanner used for pairing now rotates with the device. The camera used to always open in
  landscape, whichever way the device was held.

## 1.5.0 (30) - 2026-09-23

### en
- An available update now has a "Show changes" button. It lists everything that changed since the
  version installed on this device, not just the newest entry.
- The "Later" button is gone from the update card. It remembered nothing, and a downloaded update
  should not be dismissible.

## 1.4.3 (29) - 2026-09-23

### en
- The "Offline, using saved configuration" banner clears itself when the network comes back, or when
  you return to the app. It used to stay on screen until the app was reopened, long after the network
  had recovered.

## 1.4.2 (28) - 2026-09-23

### en
- The floating bubble no longer shows green while the connection is down and the app is reconnecting.
  It is amber in that state, matching what the stream tab says.

## 1.4.1 (27) - 2026-09-23

### en
- The floating button comes back by itself after the device restarts and after the app is updated.
  The app starts in the background: no window, no screen capture, no stream.
- The first tap on the bubble after a restart goes through the system screen-capture consent, exactly
  as it does when starting from the app.
- The button no longer switches itself off when settings have not loaded yet, or when the overlay
  window could not be attached.

## 1.3.4 (25) - 2026-09-23

### en
- The app checks for a newer version by itself, at most once a day, and the About tab has a
  "Check now" button.
- A new version can be downloaded and installed from inside the app. The downloaded file is checked
  against its checksum and signature, and the system installer does the install.
- Downloading and installing are blocked while streaming.

## 1.2.7 (20) - 2026-09-20

### en
- A stream survives network outages. It comes back by itself once the link returns, and never asks
  for screen-capture consent again.
- While reconnecting the bubble is amber and the stream tab shows the attempt number and the reason
  for the drop. Stop keeps working the whole time.
- When a link drops UDP media, the app switches to TCP by itself for the rest of the session.
