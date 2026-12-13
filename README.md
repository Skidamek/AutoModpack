# AutoModpack

Drop AutoModpack into your server's `mods` folder and your friends' `mods` folder. They join your server, click download, restart once, and they are on your exact modpack. Every mod, config, resource pack, and shader. Next time you update the server, their game updates itself before it even finishes launching.

No custom launcher. No extra port to open. No pack hosting account. Just Minecraft.

<p align="center">
    <a href="https://modrinth.com/mod/automodpack"><img src="https://img.shields.io/modrinth/dt/k68glP2e?logo=modrinth&label=&style=flat&color=242629" alt="Modrinth Downloads"></a>
    <a href="https://www.curseforge.com/minecraft/mc-mods/automodpack"><img src="http://cf.way2muchnoise.eu/639211.svg" alt="CurseForge Downloads"></a>
    <a href="https://github.com/Skidamek/AutoModpack/releases"><img src="https://img.shields.io/github/downloads/skidamek/automodpack/total?style=round&logo=github" alt="GitHub Total Downloads"></a>
</p>

<p align="center">
    <img src="https://raw.githubusercontent.com/Skidamek/AutoModpack/main/.github/assets/first-join.gif" alt="AutoModpack first-join flow: verify server certificate, review modpack, download, and restart" width="760">
</p>

## Why AutoModpack

Other modpack syncing setups tie you to one launcher, require publishing every tweak on Modrinth or CurseForge, or rely on external tools and separate hosting. AutoModpack handles all of it inside Minecraft itself. Whatever is on your server is immediately on your players' clients, with almost nothing for them to do.

- **Your friends keep their launcher.** Official launcher, Modrinth App, Prism, Pandora, CurseForge App, ATLauncher, whatever they already use. Nobody has to migrate their whole setup just to join your server. (And on Prism, MultiMC, or unsandboxed Pandora, AutoModpack can even switch their Minecraft and loader version for them when you upgrade.)
- **One small jar works everywhere.** The same single file covers Fabric, Forge, and NeoForge across supported Minecraft versions and operating systems. [Supported versions](https://moddedmc.wiki/en/project/automodpack/latest/docs/compatibility/game-versions).
- **No extra ports or file hosts.** By default, AutoModpack rides your normal Minecraft server port and builds the pack from your `mods` folder on its own. If you have a more custom setup, hosting options are configurable to fit it.
- **Updates happen on launch.** After the first join, updates download and apply while Minecraft is starting up.
- **Mod authors keep their downloads.** Mods, shaders, and resource packs download straight from Modrinth and CurseForge whenever possible. Your server only sends files that are not on those platforms, or steps in as a fallback.

## It does not hijack your game

- **Your own files stay separate.** Pack mods load from their own folder, completely separate from your `mods` folder.
- **Your settings stay yours.** Edits you make to e.g. `options.txt` or other server defined editable files are kept across updates, and only replaced if the server pushes a newer version of that file (with your previous copy saved in history).
- **Keep your personal mods, skip heavy extras.** Pin your own client mods, and toggle optional groups the server offers (like shaders, minimaps, or performance packs) right in-game so someone on a weaker laptop is not stuck at 12 FPS.
- **One instance, multiple servers.** Hop between different modded servers from the Multiplayer screen, read patch notes, roll back if an update breaks something, or remove a pack and get your previous files back. Shared mods are cached once on disk, so you never download the same file twice.

<p align="center">
    <img src="https://raw.githubusercontent.com/Skidamek/AutoModpack/main/.github/assets/group-selection.png" alt="AutoModpack in-game group selection screen showing Distant Rendering, optional client mods, and per-OS compatibility" width="760">
</p>

## Full control for server owners

Zero config gets you running in two minutes, and when you want to get fancy, you never hit a ceiling:

- Ship anything: mods, configs, resource packs, shaders, client-only mods, scripts, even custom waiting music while players download.
- Organize optional groups with dependencies, conflicts, and per-platform rules.
- Preview changes before they go live, write patch notes players see in-game, and revert a broken update with a single command.

## Get running in 2 minutes

1. Download AutoModpack from [Modrinth](https://modrinth.com/mod/automodpack), [CurseForge](https://www.curseforge.com/minecraft/mc-mods/automodpack), or [GitHub Releases](https://github.com/Skidamek/AutoModpack/releases).
2. Drop the jar into `mods/` on your server and your client. (Just in case, backup first or use a fresh launcher instance.)
3. Start the server. It generates the pack automatically.
4. Join from your client. On first join, AutoModpack asks to verify the server's certificate fingerprint (look for `fingerprint` in logs or run `/amp host fingerprint` on the server to get it), then shows the pack to download. Restart once, and play.

Everything beyond the defaults (removing the fingerprint prompt, custom files, optional groups, proxies, static hosting) is in the [documentation](https://moddedmc.wiki/en/project/automodpack/docs).

## Is it safe?

Letting a server send you mods should make you suspicious. AutoModpack pushes security as far as a Minecraft mod possibly can:

- Connections are encrypted and the server's certificate is verified on first join, so an impostor server gets caught. Verification can be manual, pinned in the server address, backed by DNSSEC or a CA certificate, or pre-seeded with an admin-supplied bootstrap file.
- Your modpack is only downloadable by people who can join your server in the first place, so whitelists and bans are respected by the modpack host.
- Every file is hash-checked before it touches your game.
- Any mod jar that is not listed on Modrinth or CurseForge is blocked during startup updates and called out in red in-game with a file list and a 10-second pause before you can accept it.

Still, be realistic: mods are code running on your PC. AutoModpack proves you are talking to the real server, not that the server owner is trustworthy or unhacked. **Only use it on servers you trust.** For real isolation, run Minecraft inside a sandboxed launcher like [Pandora](https://pandora.moulberry.com/), the [Modrinth App](https://modrinth.com/app), or a Flatpak launcher on Linux. Full details in [Security](https://moddedmc.wiki/en/project/automodpack/latest/docs/security).

## Community & support

Questions and bug reports belong on [Discord](https://discord.gg/hS6aMyeA9P) or [GitHub Issues](https://github.com/Skidamek/AutoModpack/issues).

Thanks to all [contributors](https://github.com/Skidamek/AutoModpack/graphs/contributors), early testers for reaching out and giving feedback, Suerion for user triage, Hyperdraw for the mod icon, and everyone supporting the project on [Ko-fi](https://ko-fi.com/skidam).
