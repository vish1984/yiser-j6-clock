# J6 Clock

Turns button presses on a **JieLi Yiser-J6** BLE remote into a time, for a clock
routine. No firmware hacking: pair the J6 to the phone like any Bluetooth
remote, keep this app in the foreground, and it reads the button events the OS
delivers. **The app never writes to the device.**

## How to get the APK
Every push to `main` builds the APK on GitHub Actions. Grab it from either:
- **Releases** → latest `build-N` → `app-debug.apk`, or
- the **Actions** run → artifact `j6-clock-debug-apk`.

Install it on the phone (enable "install unknown apps" for your browser/files app).

## Using it
1. **Pair** the J6 in Android Bluetooth settings.
2. Open J6 Clock. In **LEARN** mode, tap a button (↑ ↓ ← → or ● CENTER), then
   press that physical button on the J6. It binds whatever the button actually
   sends — a key code *or* a mouse move (the J6 reports as `hid_mouse`, so the
   arrows may come through as pointer moves; the app handles both). The raw log
   shows every event for reference.
3. Switch to **CLOCK** mode.

## Clock code
Arrows are clock directions; press two. First press = the nearer side.

| Hour | Pair | Hour | Pair | Hour | Pair |
|---|---|---|---|---|---|
| 12 | ↑↑ | 4 | →↓ | 8 | ←↓ |
| 1 | ↑→ | 5 | ↓→ | 9 | ←← |
| 2 | →↑ | 6 | ↓↓ | 10 | ←↑ |
| 3 | →→ | 7 | ↓← | 11 | ↑← |

- **Hour** = 2 arrows. **Minute** = 2 more arrows → nearest 5 (same table, value
  maps to `(v % 12) × 5`: ↑↑=:00, ↑→=:05, →↑=:10, →→=:15, … ←←=:45, ↑←=:55).
- **CENTER** = reset.
- Example: `→↑` then `↓↓` = **02:30**.

## Notes
If LEARN shows the arrows arriving as `MOUSE_*` moves rather than key codes,
that's expected for an air-mouse and already supported. If a button sends
something unusual, the log will show it — send me the codes and I'll adjust the
mapping logic.
