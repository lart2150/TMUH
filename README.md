# TMUH — TiVo Mini Upgrade Helper

Version 2.0rc1

**TMUH moves a TiVo Mini between TE3 and TE4, in both directions**, using TiVo's own app:

| | Direction | Works when | Status |
|---|---|---|---|
| **Upgrade** | TE3 (20.x) → TE4 (21.x) | The Mini runs TE3 | Tested |
| **Downgrade** | TE4 (21.x) → TE3 (20.x) | The Mini runs TE4 **and its host DVR runs TE3** | Experimental, not yet tested with a TE3 host. Clears all settings on the Mini |

> **Not affiliated with TiVo or Xperi.** TMUH is an independent, unofficial tool. It is not made, endorsed or
> supported by TiVo Inc., Xperi Inc. or any of their affiliates. "TiVo" and "TiVo Mini" are trademarks of their
> respective owners, used here only to describe the devices the tool works with. Use it at your own risk.

## Why it's needed

A TE3 Mini (software 20.x) that tries TiVo's official "Experience 4 Upgrade App" shows the **blue dog**
("Please check your internet connection"). The app is still online, but the Mini's built-in browser
(Opera 12.51, 2012 certificate store) doesn't trust www.tivo.com's current certificate (Sectigo R46 root),
so it never loads. The TE4 browser can't open www.tivo.com either, so a downgrade has the same problem.

TMUH runs a small web server on your PC. The server fetches TiVo's real upgrade app over HTTPS and hands it to the
Mini over plain HTTP. TMUH then tells the Mini to open it. The change itself is TiVo's own flow: the app's
"Upgrade" or "Downgrade" button makes the Mini ask TiVo's servers to move it to the TE4 or TE3 software map. The Mini
then makes a service call. For a downgrade, the Mini checks its host DVR first.

## Upgrade to TE4

Needs Java 11 or newer (`java -version`).

```
java -jar tmuh.jar
```

1. **TiVo Mini**: TMUH lists the Minis it finds, with their software version and `[TE3]`/`[TE4]`.
   TE4 boxes answer mDNS right away. TE3 Minis announce themselves about once a minute, so give it up to a minute.
   If yours doesn't appear, use **Add by IP…** (the IP is on the Mini under Settings › Network).
2. **Media Access Key**: the MAK of the TiVo account the Mini belongs to. Any DVR on that account shows it under
   Settings › Account & System Info › Media Access Key.
3. **This PC's address** / port: picked automatically (the PC address that can reach the Mini). Port 8099 by default.
4. **Check Mini** (optional) logs in with the MAK and shows the Mini's exact software version.
   **Open upgrade app on Mini** starts the web server, presses the TiVo button, and opens the app on the TV.

On the TV: **Upgrade** → confirm the remote check → **thumbs-up ×3 + Select**. Keep TMUH open until the Mini
has left the app. You can watch the Mini's requests in the log.

## Downgrade to TE3 (experimental)

Fill in the form as for an upgrade (steps 1–3), then press **Downgrade to TE3 (experimental)**.

**Only for a TE4 Mini whose host DVR runs TE3.** The button opens the same TiVo app in its own "Mini
downgrade" mode (`clientUiType=hydra&hostUiType=encore`). On the TV: **Downgrade** → **thumbs-down exactly ×3 + Select**
(a fourth thumbs-down starts the count over). The app then calls `softwareMapChangeRequest(false)`.

- **With a TE4 host it does nothing.** The Mini checks its host first, and if both are on TE4 it drops the request. The
  app doesn't say so: the Mini just connects to the TiVo service and stays on TE4. Unplugging the host doesn't help.
- **With a TE3 host, expect to confirm twice.** The Mini doesn't act on a request from a page TMUH opened. It checks its
  host, and if that runs TE3 it should open TiVo's own downgrade page. Confirm there. That page will probably show the
  blue dog, because the TE4 Mini's browser doesn't trust tivo.com's certificate either. If so, press **Close app on Mini**,
  then **Downgrade to TE3** again, and confirm: the Mini should accept it this time
  ([details](UPGRADE-DOWNGRADE.md#2-the-mini-decides)).
- **Not yet tested with a TE3 host.** Tested on a 21.11.1 Mini with a TE4 host: the app opens and accepts the
  confirmation, and the Mini then ignores the request as described above.
- All settings on the Mini are cleared and Guided Setup must be repeated. TiVo says it takes about an hour; don't unplug
  the Mini meanwhile.
- Afterwards the Mini can't be used with a TE4 DVR.
- TMUH refuses to do this on a DVR, where a downgrade deletes all recordings.

## Debug log

**Debug log** is on by default (untick it to turn it off). The log then also shows:

- `[page] …`: the app's own console output, JavaScript errors, the remote keys it receives, and the upgrade call
  (`softwareMapChangeRequest(true) called` / `… result: success` or `ERROR …`). It comes from a small script the
  proxy adds to the app page.
- `[debug] …`: the Mini browser's built-in debugger (Opera Dragonfly), which connects back to the PC on TCP 7001.
  Every request the browser makes, to any server, plus the browser's own error console. Allow Java inbound on TCP 7001 too.

## Troubleshooting

- **Getting out of the app**: the remote's TiVo / My Shows keys don't close the Mini's browser, and neither does
  launching the app again. Press **Close app on Mini**: it sends the Mini to a native screen (the DVR connection screen),
  which closes the browser. Back (or Left) on the app's first screen also exits, by the app's own design. If all of that fails, unplug
  the Mini and plug it back in.

- **MAK refused**: make sure it's the MAK for the account the Mini is on. A Mini that sat unplugged for a long
  time (years) has expired keys. Let it connect to the TiVo service once (it reboots afterwards), then try again.
- **Navigate succeeds but nothing appears in the log from the Mini**: Windows Firewall is blocking inbound TCP 8099.
  Allow Java on private networks when Windows asks, or pick another port.
- **The Mini opened the browser but shows the blue dog**: the URL wasn't the local one. Go home and press the
  button again. A browser that's already open ignores new launches: press My Shows / TiVo to close it first.
- **"Watch Video"**: TiVo has removed the tutorial video (404 on tivo.com), so it won't play. It isn't needed.
- **"Upgrade Error" after the thumbs-up**: on one tested Mini, the app showed an error even though TiVo's server had
  already accepted the change. Do a service call (Settings › Network › Connect to the TiVo service now) and see
  whether the update is offered. [Why this happens](UPGRADE-DOWNGRADE.md#why-upgrade-error-can-appear-when-tivo-accepted-the-change).

## How it works

What the upgrade and downgrade do inside the Mini: [UPGRADE-DOWNGRADE.md](UPGRADE-DOWNGRADE.md).

| Step | Detail |
|---|---|
| Discovery | mDNS `_tivo-mindrpc._tcp` / `_tivo-device._tcp` (TXT: `TSN`, `swversion`, `platform`) + TiVoConnect UDP beacons on port 2190 (`identity`, `swversion`, `machine`). Mini TSNs start with A90/A92/A93. 20.x = TE3, 21.x = TE4. |
| Login | Mind RPC (`MRPC/2`) over the websocket on TCP 1502, `bodyAuthenticate` with `makCredential`, then `bodyConfigSearch` for TSN and version. |
| Proxy | `/hydra/…` and `/tivo-assets/…` → `https://www.tivo.com/…`; `/__ext/<host>/…` → `https://<host>/…` (jQuery from ajax.googleapis.com). Absolute https URLs in HTML/JS/CSS/.res files are rewritten to those paths. Only `*.tivo.com`, `*.googleapis.com` and `*.gstatic.com` are fetched. |
| Launch | `keyEventSend {event:"tivo"}`, then `uiNavigate x-tivo:web:http://<pc>:8099/hydra/upgrade/retail/index.html?reason=auto&clientUiType=encore&hostUiType=hydra&hostName=…&tivo_browser_args=--allow-softwaremap-request`. The `tivo_browser_args` flag is required: it keeps the browser open on a LAN page and turns on `softwareMapChangeRequest` in the page's `tivo` API. |

Never add `force=true` to the URL: it makes the app skip the confirmation screens.

## Build

```
build.cmd        (Windows)
sh build.sh      (macOS / Linux / Git Bash)
```

Plain JDK only (javac + jar), no dependencies. Output: `tmuh.jar`.

## License

Copyright (C) 2026 the TMUH contributors.

This program is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or
(at your option) any later version. It is distributed in the hope that it will be useful, but WITHOUT ANY
WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
See [LICENSE](LICENSE) for the full text.

TMUH doesn't contain or redistribute any TiVo software or web content. The upgrade app is fetched from
tivo.com at run time and passed through to your own Mini.
