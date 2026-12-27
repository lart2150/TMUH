# What the upgrade and downgrade do

Notes on what happens inside a TiVo Mini when it moves between TE3 (20.x, "encore") and TE4 (21.x, "hydra").
TMUH (TiVo Mini Upgrade Helper) can open TiVo's app for either direction; see the [README](README.md) for how to use it.

**Where this comes from**

- *Observed*: seen on our own Minis (model A93, `20.7.4d.RC15` and `21.11.1.v22`) in December 2026, in logs, packet
  captures and on screen.
- *From the image*: worked out from TiVo's web app and the software images.
- *Inferred*: our best explanation, not confirmed.

Other models (A90, A92) weren't tested.

## In short

| | Upgrade (TE3 → TE4) | Downgrade (TE4 → TE3) |
|---|---|---|
| Who can start it | Any launch of the app, so TMUH works | Only the Mini itself, by opening the app when its host runs TE3. A request from TMUH just makes it check the host |
| Request to TiVo | `softwareMapChangeRequest`, `isUpgrade: true` | the same, `isUpgrade: false` |
| Install command | `SoftwareUpgrade.tcl -sls` | `SoftwareUpgrade.tcl -sls -reset -force` |
| Database version check | yes | skipped |
| Settings | kept, database converted | **wiped**, Guided Setup starts over |
| Old software | stays in the other slot | stays in the other slot |

## 1. The web app

Both directions use the same page on tivo.com. It picks the operation from two URL arguments *(from the image)*:

| `clientUiType` | `hostUiType` | Operation |
|---|---|---|
| encore | hydra | Mini upgrade |
| hydra | encore | Mini downgrade |
| encore | encore | DVR upgrade |
| hydra | hydra | DVR downgrade |

After the confirmation (thumbs-up ×3 or thumbs-down ×3, then Select) it calls `softwareMapChangeRequest(true)` or
`(false)` in the Mini's own software. If that reports success, the page opens the "connect to the TiVo service" screen.
The page itself installs nothing. The count must be exact: any extra or different key starts it over.

## 2. The Mini decides

The Mini's software receives the call *(from the image)*:

- **Upgrade:** it goes straight on to step 3, whoever opened the app.
- **Downgrade:** it goes on only if it had opened the app itself, which it does when it finds that the host runs TE3.
  Otherwise it answers "success" and checks the host:
  - host on TE4: logs `Compatible UI type found, rest.` and does nothing *(observed)*
  - host unreachable: starts a timer to check again *(observed)*
  - host on TE3: opens TiVo's own downgrade page *(not tested)*. From then on it accepts a downgrade request, and it
    doesn't check which copy of the page sent it. That matters because the TE4 browser can't load tivo.com directly either
    (blue dog, *observed*), so the second confirmation probably has to come from TMUH's copy *(inferred)*

Because the answer is "success" either way, the page still moves on to the service connection. **A service call after a
downgrade request doesn't mean the downgrade was accepted.**

## 3. TiVo's record changes

The Mini sends `softwareMapChangeRequest {bodyId, isUpgrade}` to TiVo's server, which moves its serial number between two
software groups *(observed)*: `SW_retail_encore` (TE3) and `SW_released` (TE4).

The group decides what TiVo answers when the Mini asks which software to run (`HServer.cgi`, plain HTTP) *(observed)*:

| Group | Mini reports TE3 | Mini reports TE4 | Mini reports `reset` |
|---|---|---|---|
| TE4 | TE4, with download links | nothing to do | TE4, with download links |
| TE3 | nothing to do | TE3, **no links** | TE3, with download links |

So a normal service call never downgrades a Mini: TiVo names the TE3 version but sends nothing to download. Only the
downgrade command, which reports `reset`, gets the files.

## 4. The install

The Mini waits a minute (TE4 also closes all apps first), then runs `SoftwareUpgrade.tcl` *(from the image; the downgrade
install was observed)*:

1. Asks TiVo for the version and download links.
2. `FirstStageInstaller` gets the manifest and the installer bundle, and checks the bundle's signature.
   For an upgrade it also refuses an older database version (TE3 is 15.15, TE4 is 16.20). The downgrade skips that check.
3. `SecondStageInstaller` writes the kernel and system image to the slot that isn't in use, compares their SHA-256 with
   the manifest and checks the kernel's signature.
4. It switches the boot slot. The old system isn't touched.
5. Downgrade only: `TriggerFastCDE.tcl` creates `/db/fastcnde.start`, which schedules the wipe.
6. The Mini reboots.

The two slots are kernel/system `sda3`/`sda4` and `sda6`/`sda7`.

## 5. The first boot

**Upgrade:** the new system sees an older database, converts it and carries on. Settings stay. *(from the image)*

**Downgrade:** TE3 finds `/db/fastcnde.start` early in the boot and wipes *(from the image)*:

| Area | What happens |
|---|---|
| MFS (`sda10`–`sda13`) | Reformatted: settings, network and host setup, keyring |
| `/db` (`sda14`) | Deleted, except `Cablecard`, `config.cfg`, `config.last.cfg`, `mocaConfig.cfg`, `StagingMode` |
| `/var` (`sda9`) | Kept, apart from temporary, cache and package files |
| Other system slot | Kept (TE4) |

The keys are gone too. The login port (1502) stayed closed until Guided Setup's first service call, and the MAK was refused
for a short while after that, then worked without a restart *(observed)*.

**If the wipe doesn't run**, TE3 finds TE4's newer database and stops on an error screen (`Detected software downgrade!`)
*(from the image, not observed)*. Two ways that could happen: the script can't write the trigger, which it only logs as a
warning, or `/db` is in use at boot, in which case the wipe is skipped and the trigger is deleted anyway.

## What we saw

**Upgrade with TMUH:** about 10 minutes from "Upgrade in Progress" to the TE4 Home screen, about 6 of them restarting.

**Downgrade request with a TE4 host:** the Mini ignored it, made a normal service call and stayed on TE4.

**Downgrade done by hand:** with root access on a Mini with a TE4 host, we sent the step 3 request directly to TiVo and ran
the step 4 command ourselves.

- The first try stalled while writing the system image, and the watchdog restarted the Mini. It came back on TE4, unharmed,
  because the boot slot hadn't been switched. The apps were still running, and we were capturing traffic on the Mini.
- The second try, in standby and with less write buffering, finished in a few minutes. We checked that the boot slot had
  switched and the wipe trigger existed before rebooting.
- TE3 showed "Almost there… Just a few minutes more." and was on the network about 8½ minutes after the reboot. It came up
  in Guided Setup as `20.7.4d.RC15-A93-6-A93`.
- Guided Setup's service call succeeded and offered no update. Setup then stopped at "TiVo DVR Not Found" (V70), because
  there was no TE3 DVR to connect to.

## Why "Upgrade Error" can appear when TiVo accepted the change

The Mini reports an error to the page if *either* the request to TiVo *or* the install command fails *(from the image)*. The
install command also counts "TiVo has nothing to install" as a failure. The Mini where we saw this error was already running
TE4, so the group change worked but there was nothing to install, which fits *(inferred)*. On a Mini still running TE3,
the error can also mean the download or install failed.
