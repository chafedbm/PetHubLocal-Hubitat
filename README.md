# PetHubLocal for Hubitat

Connect Hubitat to a PetHubLocal custom Sure Petcare hub using an MQTT broker. One app creates the bridge, one device per cat, and one device per cat flap automatically.

PetHubLocal custom hub firmware is Peter's project. This repository provides the Hubitat integration.

## MQTT setup

1. Set up an MQTT broker such as Mosquitto on an always-on device reachable by Hubitat and PetHubLocal. Create a broker username and password and allow the account to publish and subscribe under `PetHubLocal`.
2. In PetHubLocal, open **Configuration → MQTT & Home Assistant**. Enable **MQTT**, enter the **Broker URI** (for example `mqtt://192.168.1.100:1883`), and enter the **Username** and **Password** you set up on the broker. Leave **PetHubLocal Base Topic** as `PetHubLocal` and the generated **MQTT Client ID** unchanged. Save the configuration.
3. Install this integration using HPM, then add **PetHubLocal Manager** under **Apps → Add User App**. Enter the same broker address using Hubitat's format (`tcp://192.168.1.100:1883`), the broker username and password, and the same base topic. Save the app.

For flap custom modes, set **PetHubLocal URL for flap settings** to the NanoC6's local HTTP address as reachable from Hubitat. The default is `http://pethub.local`. Use its LAN IP if Hubitat cannot resolve the name. The flap driver's `setCustomMode` command accepts `doubleTag`, `extendedRange`, `nonSelectiveExit`, `metalMode` or `fastLocking` and `on` or `off`. It preserves the other custom mode bits. The reported configuration must arrive over MQTT for the pending change to clear. The firmware may report the configured selection without independently confirming physical application.

The app creates the cat flap and registered-pet devices as discovery messages arrive. Home Assistant discovery and IEEE debugging can remain disabled.

Use **Save & test connection** on the first setup screen to submit the broker settings and open the connection status view. The app uses Hubitat's `installOnOpen` option to make the bridge available immediately. The status view refreshes automatically and returns to the settings page after success, failure, authentication rejection or timeout. The result remains visible on the settings page. The form does not refresh while you edit. **Done** saves and closes the page.

The app shows connection status in color. An invalid broker URL is rejected before connecting. If a valid address cannot be reached, check the address, port and network. Authentication rejection is shown when Hubitat reports it; some brokers return only a generic connection failure.

Connection attempts have a 5-second watchdog. If Hubitat has not reported a connection by then, the manager displays a timeout and the bridge attempts to disconnect. Hubitat may still be finishing its underlying network call. The bridge retries periodically.

Each manual connection test displays the result for that specific attempt. Automatic retries do not replace the test result. Start another test to check changed settings.

## Install with Hubitat Package Manager

1. Install Hubitat Package Manager (HPM) if it is not already installed.
2. In HPM choose **Install** → **From a URL** and enter:

   `https://raw.githubusercontent.com/chafedbm/PetHubLocal-Hubitat/main/packageManifest.json`

3. Finish the HPM installation. In Hubitat choose **Apps** → **Add User App** → **PetHubLocal Manager**.
4. Enter the broker URL (for example `tcp://192.168.1.10:1883`), MQTT username and password. Leave the base topic as `PetHubLocal` unless you changed it on the custom hub. Save the app.
5. Check the app's MQTT status and the automatically created devices under **Devices**. The custom hub must be connected to the same broker and publishing its discovery state.

You can also add the [custom repository](https://raw.githubusercontent.com/chafedbm/PetHubLocal-Hubitat/main/repository.json) in HPM settings. The package URL above works without waiting for inclusion in HPM's default catalog.

## Requirements

- A working PetHubLocal custom hub paired with the cat flap and configured to use MQTT.
- An MQTT broker reachable by both Hubitat and the custom hub. Mosquitto is one option. A broker on an existing always-on computer is fine. Use a dedicated account with permission to read the discovery topics and publish commands on the configured base topic. Keep the broker on your trusted network.
- Hubitat must be able to resolve the broker hostname or reach its IP address and port. An IP address is often simplest. The app does not install a broker or configure the custom hub.

No virtual devices need to be created manually. If you already installed the app or drivers by hand, use HPM's **Match Up** where available and review the matches before accepting, or remove the unused manual installation before installing the package. Avoid running two managers against the same hub.

## What gets installed

- **PetHubLocal Manager** is the Hubitat app that stores broker settings, discovers devices and creates children.
- **PetHubLocal MQTT Bridge** maintains the single broker connection.
- **PetHubLocal Pet** provides one presence sensor per pet across all doors. `lastDoor` identifies the door used for the latest reported movement. The indoor-only switch applies to all assigned doors. On requests indoor only and off requests normal access on all of them.
- **PetHubLocal Cat Flap** provides flap-wide lock modes, four native curfew periods and `setPetAccess(petId, mode)` for a specific pet at that door. The `registeredPets` attribute lists pet IDs, names and reported modes as JSON. `petAccess` lists IDs and modes. Rule Machine can call the door command for door-specific schedules.

The pet's `accessMode` is `mixed` when its doors disagree. The switch is off for mixed access; use `setAccessMode` to explicitly set all doors to normal or indoor only. An unknown mode means the available reports do not establish a uniform setting.

Upgrades from the per-door pet model reuse one existing pet device where possible. Additional legacy duplicates are marked in `syncStatus` and left in place so their automations can be migrated manually. The reused pet switch now controls all assigned doors. Review existing automations before enabling them. Fresh installations create only one pet device per pet.

State comes from the custom hub. A command remains pending until reported state confirms it and times out after 90 seconds. Keep the doorway secured during the first live permission test. Device events follow Hubitat's retention settings; this integration has no separate long-term movement database.

## Updates

HPM checks the package manifest for a newer version according to its update settings. Choose **Update** in HPM to install an available release or enable automatic updates for this package in HPM settings. The installation URL stays the same.

For maintainers, increment the embedded version of each changed Groovy file and its matching `version` in that component's manifest entry. Update `dateReleased` and `releaseNotes`, then push to `main`. Keep component IDs and URLs stable. A code change alone does not announce an HPM update.

The top-level manifest version is held at `2.1.4` as a migration marker for installations made before component versioning. The migration can reinstall all four files once. Leave that marker unchanged for routine releases so HPM compares component versions. HPM can then select only the changed components.

## Manual installation

If needed, save the three driver files in **Drivers Code** and `PetHubLocalManager.groovy` in **Apps Code**. Then add and configure the app as above.

## Verification

Groovy compilation and simulated discovery and routing tests passed against the observed custom-hub topic formats. Hubitat installation and live permission changes have not yet been verified.
