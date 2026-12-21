An Velocity, Resie, Folia plugin, for seamless connections around the world 
- This plugin makes shards, regions like shard-1, all the way to shard-4 is to fix lag. Imagine your server got 5000 players in the same world. It lags. But with this plugin there will be diffrent regions, 
 
- Check config.yml to set your border for shard-2

## How to setup

Get the plugin and put it in your "Plugins" file 
Start the server.
open config.yml and change id: "shard-1" to shard-2 if you got 2 shards - Teleport to 12450. 
You will see a Particle floating. Thats the border. If it green other server works. If is red Server offline

- GREEN = ONLINE
- RED = OFFLINE
  
Test it out, Check if it works and enjoy your lag-free experience.

- dont forget to set up your velocity.toml!
- names are "shard-1", "shard-2"

## Velocity Setup

```toml
[servers]
# Configure your servers here. Each key represents the server's name, and the value
# represents the IP address of the server to connect to.
shard-1 = "YOURSERVERIP:25566"
shard-2 = "YOURSERVERIP:25567"

# In what order we should try servers when a player logs in or is kicked from a server.
try = [
    "shard-1","shard-2"
]

```

## Commands

| Command | Aliases | Permission | Target | Description |
| --- | --- | --- | --- | --- |
| `/glotian` | `/goliath`, `/goltian` | None (Help) | Console / In-Game | Displays the core administrative cluster help overview and current connected shard ID. |
| `/glotian reload` | `/goliath reload`, `/goltian reload` | `glotian.admin` (OP) | Console / In-Game | Hot-reloads `config.yml`, coordinate tiles in `GridManager`, and particle/combat values in `SeamBoundaryEngine` without restarting Folia. |
| `/glotian maintenance <shard>` | `/goliath maintenance`, `/goltian maintenance` | `glotian.admin` (OP) | Console / In-Game | Toggles a shard in or out of maintenance mode via Redis (`shard:maintenance:<shard>`). While enabled, its border turns solid RED, blocking crossings with a maintenance warning. |
| `/glotian test <shard>` | `/goliath test`, `/goltian test` | `glotian.admin` (OP) | Console / In-Game | Live diagnostics probe: pings Redis, checks if the target heartbeat exists, and reports heartbeat age (ms), player count, regional TPS, and MSPT. |
| `/glotian debug` | `/goliath debug`, `/goltian debug` | `glotian.debug` (OP) | In-Game Only | Toggles the real-time MiniMessage HUD on your actionbar, showing current shard, seam distance, Redis latency, and active ghost entities. |

## Features & Requirements

Seemless GhostBlocks so it feels real

* NEEDED PACKETEVENTS
* NEEDED VELOCITY
* RESIE
```

```
