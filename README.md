# TV Nudge

A small Android TV app that draws screen-time messages over whatever is on screen (apps and HDMI inputs), and can
count down to a lock. It is driven by plain HTTP requests from the local network, so a phone shortcut, a cron job
or a NAS service can trigger it.

Plain Java, no dependencies, no internet use. Built for a Hisense Google TV (Android TV 14); it should work on
any Android TV 10 or newer.

## What it does

| Request | Effect |
|---|---|
| `/notify?text=...&seconds=10` | Banner at the top of the screen for the given time |
| `/countdown?minutes=15&text=...` | Banner now, reminders at 30, 10, 5 and 1 minutes, a corner timer for the last minute, then a lock. `text` is the lock-screen message |
| `/cancel` | Stop a running countdown |
| `/lock?text=...` | Lock now: full-screen black cover, sound muted, remote keys swallowed. After 60 seconds the TV is asked to sleep |
| `/unlock` | Remove the lock and unmute |
| `/sleep` | Ask the TV to sleep now |
| `/status` | JSON: screen on or off, screen-on time for this session and for today, lock and countdown state |

Every request needs the token, as an `X-Token` header or a `token` parameter. GET and POST both work.
Countdown and lock state are saved on the TV, so they survive a reboot, and the app starts itself on boot.

## Setup

1. `cp config.example.json config.json` and fill it in. `config.json` is in `.gitignore`: it holds the TV's
   address, its adb name and the API token (`openssl rand -hex 16`). The port and token are compiled into the app.
2. Switch on Wireless debugging on the TV and pair this computer with it once.
3. `./install.sh` builds the app, installs it, grants the overlay permission, enables the sleep service and
   starts it. adb is not needed again after that.

Needs `jq`, `adb`, JDK 17 and the Android SDK (platform 34, build-tools 34.0.0).

## Use

```bash
./nudge notify "Dinner in 10 minutes"
./nudge countdown 15 "Screen time is over"
./nudge unlock
./nudge status
```

Or from anything that can make an HTTP request:

```bash
curl -H "X-Token: $TOKEN" "http://$TV_IP:8686/countdown?minutes=15"
```

## Limits

- The lock is a cover, not a real device lock. Force-stopping or uninstalling the app in Settings removes it
  (not reachable while locked, but possible beforehand).
- The token is sent in clear text over the local network.
- Sleep uses an accessibility service, because Android TV has no device-admin support. The service handles no
  events and cannot read the screen.

## Remove

```bash
adb uninstall local.tvnudge
```
