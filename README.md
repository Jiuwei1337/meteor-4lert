# 4lert Modular (MC 26.3 + Meteor Client) v1.53
 目前包含Instant Kill的SpearKinetic和MaceSlam模塊有些小問題
 
 Modular split of the 4lert addon into a shared core + 4 independent feature packs (pure Fabric JARs).

## Modules & JARs
- **4lert-core.jar** (`addon_4lert_core`, required): Categories, `PacketTpEngine`, `SafePathFinder`, `PacketTrailRenderer`, `PacketLimiter`, `AntiSetback`, Baritone bridges, `.4` root command.
- **4lert-combat.jar** (`addon_4lert_combat`): `SpearKinetic`, `MaceSlam`, `KillAuraFov`, `KillAuraBaritone`, `KillAuraAfkGuard`, `EndermanDodge`, `ElytraChase`.
- **4lert-render.jar** (`addon_4lert_render`): `RenderPath` (with frozen translucent local player models), `EntityRadar`, `BaritoneFreecam`, `Seed` (OreSim + StructureSim + `.4 seed`).
- **4lert-move.jar** (`addon_4lert_move`): `TpPickup`, `AutoSprint` (`Sprint+`), `AutoElytraSwap`, `BaritoneElytraBoost`, `NoDelay`, `FlightPlus` (`flight+`).
- **4lert-misc.jar** (`addon_4lert_misc`): `AutoFarmer`, `LibrarianFinder`, `PrinterHelper`, `RngEnchant` (`.4 crack player`), `BaritoneTimer`, `BaritonePacketMine`, `BaritoneGui`.

## Build
```bash
./gradlew assemble
```
Compiled JARs are placed in `<subproject>/build/libs/<subproject>.jar`.

## Tests
```bash
./gradlew test
```


## Acknowledgments
Developed with AI assistance (GeminiCarbon & Opus5.5).
