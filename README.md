# TV Nudge

Two parts:

- `app/`: the Android TV app. It draws the overlays and does the locking.
- `server/`: an optional Docker service for a NAS. It gives you a control page for your phone and runs timed rules.

## The TV app

A small Android TV app that draws screen-time messages over whatever is on screen (apps and HDMI inputs), and can
count down to a lock. It is driven by plain HTTP requests from the local network, so a phone shortcut, a cron job
or a NAS service can trigger it.

Plain Java, no dependencies, no internet use. Built for a Hisense Google TV (Android TV 14); it should work on
any Android TV 10 or newer.

### What it does

| Request | Effect |
|---|---|
| `/notify?text=...&seconds=10` | Banner at the top of the screen for the given time |
| `/countdown?minutes=15&text=...` | Banner now, a reminder every 5 minutes from 30 minutes down, then every minute for the last 5, a corner timer for the last minute, then a lock. `text` is the lock-screen message |
| `/cancel` | Stop a running countdown |
| `/lock?text=...` | Lock now: full-screen black cover, sound muted, remote keys swallowed. After 60 seconds the TV is asked to sleep |
| `/unlock` | Remove the lock and unmute |
| `/sleep` | Ask the TV to sleep now |
| `/wake` | Turn the screen on |
| `/input?id=...` | Switch to one of the TV's inputs (an HDMI port, for example), turning the screen on first. The ids are listed under `inputs` in `/status` |
| `/status` | JSON: screen on or off, screen-on time for this session and for today, lock and countdown state, the TV's inputs |

Every request needs the token, as an `X-Token` header or a `token` parameter. GET and POST both work.
Countdown and lock state are saved on the TV, so they survive a reboot, and the app starts itself on boot.

### Setup

1. `cp config.example.json config.json` and fill it in. `config.json` is in `.gitignore`: it holds the TV's
   address, its adb name and the API token (`openssl rand -hex 16`). The port and token are compiled into the app.
2. Switch on Wireless debugging on the TV and pair this computer with it once.
3. `./install.sh` builds the app, installs it, grants the overlay permission, enables the sleep service and
   starts it. adb is not needed again after that.

Needs `jq`, `adb`, JDK 17 and the Android SDK (platform 34, build-tools 34.0.0).

### Use

```bash
./nudge notify "Dinner in 10 minutes"
./nudge countdown 15 "Screen time is over"
./nudge unlock
./nudge wake
./nudge input            # list the inputs
./nudge input <id>
./nudge status
```

Or from anything that can make an HTTP request:

```bash
curl -H "X-Token: $TOKEN" "http://$TV_IP:8686/countdown?minutes=15"
```

## The server

A small Python service (standard library only) that talks to the TV app.

- **Control page** at `http://<nas address>:8687`: warn-then-lock buttons, lock, unlock, TV on and off, change input, send a message,
  and the TV's screen-on time. It has no login: anyone on the network who can open it can use it.
- **Rules** in `config.json`, each run at most once a day:

  ```json
  "rules": [
    {"name": "School night bedtime", "days": ["sun", "mon", "tue", "wed", "thu"], "at": "20:15",
     "do": "countdown", "minutes": 15, "text": "Bedtime. See you tomorrow."},
    {"name": "Morning unlock", "at": "07:00", "do": "unlock"},
    {"name": "Two hour reminder", "after_screen_minutes": 120, "do": "notify", "text": "Two hours of screen time today"}
  ]
  ```

  A rule has a unique `name`, exactly one trigger (`at`, a 24-hour time in the config's `timezone`, or
  `after_screen_minutes`, the TV's screen-on time today), optional `days`, and an action in `do`: `notify`,
  `countdown`, `cancel`, `lock`, `unlock`, `sleep`, `wake` or `input` (with an `id`). A timed rule that cannot reach the TV keeps trying for 10
  minutes. The file is re-read when it changes; a rule with a mistake is skipped and listed on the control page.

### Run it on the NAS

```bash
git clone <this repo> && cd tvnudge
cp config.example.json config.json    # then fill it in: same tv_ip, port and token as the app was built with
docker compose up -d --build
```

## Limits

- The lock is a cover, not a real device lock. Force-stopping or uninstalling the app in Settings removes it
  (not reachable while locked, but possible beforehand).
- The control page has no login, so anyone on the local network can lock, unlock or switch off the TV from it.
- The token is sent in clear text over the local network.
- Sleep uses an accessibility service, because Android TV has no device-admin support. The service handles no
  events and cannot read the screen.

## Remove

```bash
adb uninstall local.tvnudge
```
