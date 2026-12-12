# Custom Velocity Proxy

Minecraft server selection, per-SMP access codes, and automatic startup and shutdown for Reviactyl. The Paper lobby has a native Minecraft menu, a protected compass, and a scoreboard. Credit: **senz**.

```text
Player → Velocity → Paper Lobby → selected SMP
            │
            └── private PHP bridge → Reviactyl/Wings
```

## Play

Join through Velocity. Click a server in **Choose an SMP**. To reopen the menu, right-click the compass or run `/servers`. To return to the lobby, run `/lobby`. To cancel an active wait, run `/joinsmp cancel`.

A locked SMP prompts for an access code. The input is visible on the player's own screen. Access lasts until disconnect or code rotation. Failed submissions are rate-limited. Velocity checks access before it wakes or connects a player to the backend, including connections requested by other proxy commands.

If the selected SMP is offline, the proxy requests a start through Reviactyl. The player waits in the lobby while Velocity checks the backend, shows startup stats, and transfers the player after a short countdown. The wait times out after three minutes. An SMP that stays empty and responds to pings receives a graceful stop after its idle timer expires. The lobby stays online.

## Configure from Reviactyl

Open **Velocity → Console**. Use the short alias or the full server UUID. Enter commands without a leading slash.

| Command | Action |
| --- | --- |
| `smp list` | Print each UUID, display name, alias, lock state, status, and idle duration. |
| `smp add <uuid> <alias> <display name>` | Add a backend with an existing Velocity route and bridge allowlist entry. |
| `smp rename skiddycult SkiddyCult SMP` | Set the name used on the sidebar and while waiting. |
| `smp button skiddycult SkiddyCult SMP (2021–2026)` | Set the button label. |
| `smp idle skiddycult 10m` | Set the idle timer. Accepts seconds, minutes, and hours, from 5 seconds to 24 hours. |
| `smp lock skiddycult` | Generate or rotate an access code. Copy it from console output and share it with invited players. |
| `smp unlock skiddycult` | Make the SMP public. |
| `smp wake skiddycult` | Request a manual start. |
| `smp reload` | Apply file edits. If validation fails, the last valid configuration stays active. |

**Velocity → Files → `plugins/smp-waiting/config.yml`** is the same config the console saves. Edit `menu-title`, `scoreboard-title`, `credit`, or the ordered `servers` list, then run `smp reload`. Leave `button` empty to use the display name. Leave `credit` empty to hide it. Leave `password-hash` empty to allow public access. Use `smp lock` to generate a new code. Generated codes can be visible in console history. The saved config holds a salted hash.

The menu supports up to 30 SMPs. The sidebar displays the first 12. If a lobby inventory is full, the plugin preserves its items and the player can use `/servers`.

## Install on Reviactyl

1. **Prepare Velocity, Paper Lobby, and game backends.** The supplied build uses Java 25 and was compiled with Velocity and Paper 26.3. Start Paper once to unpack its runtime JAR and libraries.
2. **Enable modern forwarding.** Velocity should use `online-mode = true`. Configure the Paper and game backends to accept modern forwarding with the same forwarding secret (Paper uses `config/paper-global.yml`; Fabric can use FabricProxy-Lite). Allow connections to the backends only from the proxy. Merge the [sample routes](examples/velocity-servers.toml) into the proxy's root `velocity.toml`. Keep the initial route named `lobby`. See the [forwarding guide](https://docs.papermc.io/velocity/player-information-forwarding/) and [backend security guide](https://docs.papermc.io/velocity/security/).
3. **Install the power bridge.** Copy [control.php](bridge/control.php) and the [allowlist](examples/servers.json) into a host directory such as `/opt/smp-waiting`. Put the real aliases and full Reviactyl UUIDs of the game backends into `servers.json`. Use the [systemd example](examples/smp-wait-bridge-control.service), adapting its private bind address, user, and paths. Its service account needs access to bootstrap the Reviactyl installation and read the bridge config. Install the unit and run `systemctl daemon-reload` followed by `systemctl enable --now smp-wait-bridge-control.service`.
4. **Connect Velocity to the bridge.** Generate a random bridge token privately. Put the same value in `control.secret` next to the bridge and at the root of the Velocity server. Limit file access to the service accounts and administrators. At the Velocity root, add a `control-url` file with the private URL, such as `http://172.30.50.1:25577` on an isolated same-host network. Keep that port private.
5. **Build the plugins.** On Linux run:

   ```bash
   bash build.sh /path/to/velocity.jar /path/to/initialized-paper ./dist
   ```

   Install `dist/smp-waiting.jar` in Velocity's `plugins/`, and `dist/world-selector.jar` in the Paper lobby's `plugins/`. Copy the [sample YAML](examples/config.yml) to Velocity's `plugins/smp-waiting/config.yml`, replace its placeholder UUIDs, then start both servers. Paper receives the menu and scoreboard configuration from Velocity.
6. **Test wake and sleep.** Check `smp list`. With an empty test SMP offline, join through Velocity. Try the compass and a wrong code first. Then enter a correct code and verify that the SMP starts, the countdown appears, and the proxy transfers the player. Disconnect and verify that the SMP stops after the idle interval plus the next poll. Check that another player waiting in the lobby does not prevent unrelated empty SMPs from stopping.

### Add a server

Create the backend in Reviactyl with a private allocation, configure forwarding, and copy its full UUID. Add its alias and address to `[servers]` in **Velocity → Files → `velocity.toml`**. Add the alias and UUID to the bridge's `servers.json` and restart Velocity to load the route. Then run:

```text
smp add <full-uuid> smp3 SMP Season 3
smp idle smp3 10m
```

Alternatively, add the entry to `plugins/smp-waiting/config.yml` and run `smp reload`. An SMP starts accepting players once its route, allowlist entry, and config are ready.

### Upgrade

Back up the jars, bridge, and configs. Migrate the existing labels, aliases, times, and UUIDs to the new Velocity YAML and bridge allowlist. Add `control-url` and reuse the existing secrets. Upgrade both plugins together because they share a new lobby message format. The old Paper menu config, `destinations.properties`, and `idle-seconds` are no longer read.

## Troubleshooting

- **Menu waiting for server list.** Confirm both new plugins loaded and Velocity logged the configured destinations. Run `smp reload` to validate the YAML.
- **Status stays Unknown.** Check private bridge connectivity and the Reviactyl UUID allowlist. A bridge HTTP 403 indicates a token problem. HTTP 404 indicates an unrecognized route or UUID. HTTP 409 indicates a panel server state that currently disallows power control.
- **SMP starts but nobody transfers.** Check its startup log, private allocation, and forwarding. Velocity waits for a successful backend ping.
- **An empty SMP stays online.** Check the configured idle time, verify its ping, and use `smp list` to check the status. Velocity needs a confirmed empty backend before it requests a stop.
- **An access code is lost.** Run `smp lock <alias>` again. Players already inside keep their current connection, and future entries require the new code.

Keep production YAML, bridge credentials, forwarding secrets, and generated access codes outside Git. The repository examples use placeholder UUIDs.
