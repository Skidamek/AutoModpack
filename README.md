# AutoModpack

Drop AutoModpack into your server's `mods` folder and your friends' `mods` folder. They join your server, click Install, restart once, and they are on your exact modpack. Your server's mods are included automatically, and you can add configs, resource packs, and shaders. Next time you update the server, their game updates itself before it even finishes launching.

No custom launcher. No extra port to open. No pack hosting account. Just Minecraft.

This page describes AutoModpack v5.

<p align="center">
    <img src="https://raw.githubusercontent.com/Skidamek/AutoModpack/main/.github/assets/first-join.gif" alt="Joining a server for the first time: check the server, review the modpack, pick optional groups, download, and restart" width="760">
</p>

## Why AutoModpack

Other modpack syncing setups tie you to one launcher, require publishing every tweak on Modrinth or CurseForge, or rely on external tools and separate hosting. AutoModpack handles all of it inside Minecraft itself. Whatever you put in the pack reaches your players, with almost nothing for them to do.

- **Your friends keep their launcher.** Official launcher, Modrinth App, Prism, Pandora, CurseForge App, ATLauncher, whatever they already use. Nobody has to migrate their whole setup just to join your server. (And on Prism, MultiMC, or unsandboxed Pandora, AutoModpack can even switch their Minecraft and loader version for them when you upgrade.)
- **One small jar works everywhere.** The same single file covers Fabric, Forge, and NeoForge across supported Minecraft versions and operating systems. [Supported versions](https://moddedmc.wiki/en/project/automodpack/latest/docs/compatibility/game-versions).
- **No extra ports or file hosts.** By default, AutoModpack rides your normal Minecraft server port and builds the pack from your `mods` folder on its own. If you have a more custom setup, hosting options are configurable to fit it.
- **Updates happen on launch.** After the first join, updates download and apply while Minecraft is starting up.
- **Mod authors keep their downloads.** Mods, shaders, and resource packs download straight from Modrinth and CurseForge whenever possible. Your server only sends files that are not on those platforms (like custom mods), or steps in as a fallback.

## It does not hijack your game

- **Your own files stay separate.** Pack mods load from their own folder, completely separate from your `mods` folder.
- **Your settings stay yours.** Edits you make to e.g. `options.txt` or other server defined editable files are kept across updates, and only replaced if the server pushes a newer version of that file (with your previous copy saved in history).
- **Keep your personal mods, skip heavy extras.** Mods you added yourself stay and load next to the pack, and you can toggle optional groups the server offers (like shaders, minimaps, or performance packs) right in-game so someone on a weaker laptop is not stuck at 12 FPS.
- **One instance, multiple servers.** Hop between different modded servers from the Multiplayer screen, read patch notes, roll back if an update breaks something, or remove a pack and get your previous files back. Shared mods are cached once on disk, so you never download the same file twice.

<p align="center">
    <img src="https://raw.githubusercontent.com/Skidamek/AutoModpack/main/.github/assets/group-selection.png" alt="The group selection screen: one of two shader packs, and optional mods like a minimap and Distant Horizons" width="760">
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
4. Run `/automodpack invite <your-server-address>` on the server and share the address it prints. Players who use it never see the verification screen.
5. They add it as the server address, join, and press **Install**. Restart once, and play.

Want it even easier for your friends? `/automodpack host bootstrap pin <your-server-address>` makes [starter packs](https://moddedmc.wiki/en/project/automodpack/latest/docs/hosting#bootstrap-files) they import into their launcher, with AutoModpack included. Put the address in quotes if it has a port.

Everything beyond the defaults (custom files, optional groups, proxies, static hosting) is in the [documentation](https://moddedmc.wiki/en/project/automodpack/docs).

## Is it safe?

Letting a server send you mods should make you suspicious. AutoModpack pushes security as far as a Minecraft mod possibly can:

- Connections are encrypted and the server's identity is checked on first join, so AutoModpack notices when someone else answers on your address. You can check it manually, pin it in the server address, publish it in a DNS record, use a CA certificate, or hand out a bootstrap file.
- Your modpack is only downloadable by people who can join your server in the first place, so whitelists and bans are respected by the modpack host.
- Every file is hash-checked before it touches your game.
- Any mod jar that is not listed on Modrinth or CurseForge waits for the player's approval. The game lists those files and unlocks the button after 10 seconds.

Still, be realistic: mods are code running on your PC. AutoModpack checks which server you download from. It cannot check whether the owner is trustworthy or was hacked. **Only use it on servers you trust.** For real isolation, run Minecraft inside a sandboxed launcher like [Pandora](https://pandora.moulberry.com/), the [Modrinth App](https://modrinth.com/app), or a Flatpak launcher on Linux. Full details in [Security](https://moddedmc.wiki/en/project/automodpack/latest/docs/security).

## Community & support

Questions and bug reports belong on [Discord](https://discord.gg/hS6aMyeA9P) or [GitHub Issues](https://github.com/Skidamek/AutoModpack/issues).

Thanks to all [contributors](https://github.com/Skidamek/AutoModpack/graphs/contributors), early testers for reaching out and giving feedback, Suerion for user triage, Hyperdraw for the mod icon, and everyone supporting the project on [Ko-fi](https://ko-fi.com/skidam).
