# Manual Test Notes (device dependent)

The watchdog, ADB starter and native supervisor changes in this fork cannot be
verified on a build server. These scenarios must be run on a real device.

## Prerequisites
- Android 11+ (API 30+) for wireless debugging, or a rooted device.
- Developer options enabled, wireless debugging paired (for the ADB path).
- The debug build installed (for example, `shizuku-v13.7.5-Zuher5-debug.apk`).

Logcat filter:
```sh
adb logcat -s WatchdogManager WatchdogService ShizukuStateMachine AdbStartWorker Shizuku
```

---

## 1. Root start and the native supervisor
**Goal:** the server starts, and a killed server is respawned by the supervisor.
- Start Shizuku with root.
- Kill the server:
  ```sh
  adb shell pkill -9 -f shizuku_server
  ```
- **Expected:** within ~5 seconds the server is back (`Shizuku: shizuku_server pid is <pid>` in logcat).
- **Expected:** the launcher (StarterActivity / adb session) is not blocked; the starter prints the server pid and exits.

## 2. Supervisor restart limit
**Goal:** a crash loop does not respawn forever.
- Make the server exit immediately (for example revoke a permission it needs) and kill it repeatedly.
- **Expected:** at most 5 consecutive respawns, then the supervisor gives up (`shizuku_server crashed 5 times consecutively, giving up`).

## 3. Watchdog recovery after a crash
**Goal:** the client watchdog restarts the server when the supervisor does not.
- Enable the watchdog in the settings, start Shizuku, then kill the server and immediately block the respawn (for example stop the app that hosts the shell).
- **Expected:** `Watchdog: recovery started (mode=..., attempt=1/5, delay=15000ms)`, the server comes back, and the watchdog reports `recovery succeeded`.

## 4. User stop is not undone
**Goal:** a manual stop stays stopped.
- Start Shizuku, stop it from the app (the stop action in the home screen).
- **Expected:** the server stays down; the watchdog logs `user stop requested` and does not restart it.
- Start Shizuku again from the app: the user-stop flag is cleared and the watchdog works again.

## 5. Watchdog toggle only disables the watchdog
**Goal:** turning the watchdog off does not stop the server.
- With the watchdog enabled, tap the "turn off" action on the watchdog notification.
- **Expected:** the watchdog service stops, the server keeps running, and Shizuku is not stopped.

## 6. Zombie (hung) server detection
**Goal:** an unresponsive server is detected and restarted.
- Freeze the server process:
  ```sh
  adb shell kill -STOP $(pidof shizuku_server)
  ```
- **Expected:** `Watchdog: health check failed [...]: binder transaction timed out after 3000ms`, the server is stopped, and a fresh one is started.
- Resume the frozen process afterwards; it must not fight the new server.

## 7. ADB start with a locked screen
**Goal:** the worker waits for the unlock instead of looping.
- Set the launch mode to ADB, lock the screen, and trigger a start (boot or the watchdog).
- **Expected:** the worker waits up to 30 seconds, then retries with backoff; unlocking the device resumes the start.

## 8. ADB start, wireless debugging
**Goal:** the normal wireless path still works.
- Start Shizuku with wireless debugging.
- **Expected:** mDNS discovery finds the port, the server starts, and the "starting" notification disappears.

## 9. TCP mode
**Goal:** the TCP path is not broken by the reworked starter.
- Enable TCP mode with a configured port, then start Shizuku.
- **Expected:** adbd is rebound to the TCP port, the server starts, and the wireless debugging flag is only cleared after a successful start.

## 10. Wi-Fi only later (boot on cellular)
**Goal:** the network observer restarts Shizuku when Wi-Fi returns.
- Boot on cellular with start-on-boot enabled, then connect to Wi-Fi.
- **Expected:** the start worker is enqueued and the server starts.

## 11. "Attempt now" in the notification
**Goal:** the manual retry replaces a pending worker.
- Trigger a start that cannot succeed (for example wireless debugging not authorized), then tap "attempt now".
- **Expected:** a new attempt starts immediately instead of the old one being kept.

## 12. Authenticated stop/start while ADB work is pending
**Goal:** an explicit stop cannot be undone by an in-flight or retrying ADB start, and a later explicit start clears the stop request.
- Trigger an ADB start that is waiting for Wi-Fi, authorization, or mDNS discovery.
- Send the existing authenticated `${applicationId}.STOP` broadcast (with the configured `auth` extra).
- **Expected:** the pending/retrying `adb_start_worker` is cancelled, its progress notification is removed, and no server starts afterward.
- Send the authenticated `${applicationId}.START` broadcast or tap "attempt now" on the existing start notification.
- **Expected:** the persisted user-stop flag is cleared and normal ADB startup proceeds.
- Repeat stop with the server already stopped; **expected:** it remains stopped and no queued worker restarts it.

## 13. Left alone for hours (the "it stopped on its own" case)
**Goal:** a device that dozes long enough to exhaust the recovery ladder comes back without the user starting Shizuku by hand.
- Enable watchdog and start on boot, start Shizuku over ADB, then leave the phone untouched and locked for 6+ hours.
- **Expected:** the watchdog may log up to five failed attempts while the device is asleep. That is correct - wireless debugging is off in doze.
- **Expected:** the moment the device is unlocked, logcat shows `Watchdog: device unlocked, re-checking the server` followed by `recovery started`.
- **Expected:** the server is running again without opening the app.

Logcat filter:
```sh
adb logcat -s WatchdogManager DeviceAwakeReceiver AdbNetworkObserver AdbStartWorker
```

## 14. Watchdog service brought back after doze
**Goal:** the foreground service itself does not stay dead after the platform killed it.
- Confirm the watchdog is on, then let the device doze or use a system/OEM process-kill test. Do not use Android's **Force stop** action for this scenario.
- **Expected:** on unlock, `DeviceAwakeReceiver: device unlocked, restarting the watchdog service`, and the watchdog notification returns.
- **Force Stop is different:** Android deliberately suppresses app restart until the user explicitly opens the app again. After reopening, the enabled watchdog and heartbeat should be restored.

## 15. Wi-Fi returning re-arms recovery
**Goal:** the exhausted ladder is reset when the network that the start needed comes back.
- Exhaust the recovery attempts with Wi-Fi off, then turn Wi-Fi back on without touching the phone.
- **Expected:** `Watchdog: unmetered network available, re-checking the server` and a fresh recovery attempt.

## 16. Periodic heartbeat and doze exit
**Goal:** even without unlocking the phone, the periodic WorkManager heartbeat and doze exit broadcast bring the service and server back.
- Confirm watchdog is on, let phone enter deep doze overnight.
- **Expected:** `WatchdogHeartbeat` runs periodically (min 15m), restarts `WatchdogService` if killed, and wakes watchdog to recover dead server.
- **Expected:** on exiting doze (`DEVICE_IDLE_MODE_CHANGED`), `DeviceAwakeReceiver: exited doze` triggers recovery without requiring unlock.

## 17. Watchdog survives service promotion failure
**Goal:** a temporary foreground-service restriction does not permanently disable the watchdog.
- Enable the watchdog and confirm its notification is visible.
- Put the device into a state where Android rejects foreground-service promotion (for example, a restricted doze/background window), then let the watchdog process be killed.
- **Expected:** the heartbeat remains enrolled, retries service promotion after the restriction ends, and the watchdog notification returns without opening the app.
- **Expected:** disabling the watchdog from its notification cancels the heartbeat and prevents a later retry.

## 18. Watchdog replaces a hung server without Binder stop
**Goal:** a frozen server is replaced instead of blocking the recovery path.
- Enable the watchdog and start Shizuku.
- Freeze the server process:
  ```sh
  adb shell kill -STOP $(pidof shizuku_server)
  ```
- Wait for the watchdog to report an unhealthy/zombie server.
- **Expected:** the watchdog starts a replacement through the configured root or ADB path; it does not remain stuck after the health-check timeout waiting for `exit()` from the frozen Binder.
- **Expected:** the old frozen process does not become the new `RUNNING` state. Resume or kill the old process after confirming the replacement is active.

## 19. Startup ownership and cancellation
**Goal:** boot, watchdog and manual starts do not race, and cancellation does not leave a false STARTING state.
- Start an ADB recovery while discovery or TLS negotiation is in progress.
- Cancel the pending start or close the manual starter before the handshake completes.
- **Expected:** the ADB socket closes, no late `shizuku_server` command is sent, and a subsequent manual start is accepted.
- Trigger a manual start while an automatic start is pending.
- **Expected:** only one start owns the coordinator; the other path either waits or exits without killing the successful server.

## 20. Start on boot with watchdog enabled
**Goal:** both independent boot features remain active.
- Enable start on boot and the watchdog, then reboot.
- Test once with Wi-Fi/ADB available at boot and once with Wi-Fi becoming available later.
- **Expected:** the watchdog heartbeat is enrolled before the service is started; the server start worker waits/retries as needed and starts when the network/ADB path is ready.
- Disable the watchdog while the server remains running.
- **Expected:** only the watchdog service and heartbeat stop; the running server is not stopped.
