# Codex LAN Remote

Follow the user's global AGENTS.md directory and local-configuration conventions.

- Verify desktop integration against the installed desktop Codex binary. The npm CLI may have a different protocol version.
- Separate persisted history access from access to a live desktop runtime. Never claim live synchronization from a successful history read.
- Never force writer locks, edit Codex databases/rollouts, replace desktop binaries, or stop existing Codex/EasyTier processes for a probe.
- EasyTier node status includes configuration secrets. Persist and display only explicitly selected status fields.
- Keep machine paths, generated schemas, probe outputs, credentials and personal configuration local and ignored.
- A bundled EasyTier instance and an existing system instance have separate ownership. Manage only the instance explicitly selected by the user.

## Development

- Android lives in `android`, the gateway in `server`, the desktop manager in `desktop`, and the Codex++ extension in `integrations/codexpp-live-bridge`.
- Check `git worktree list` and the current branch first. Keep worktree build outputs separate. Use `npm test` and `scripts/build-android.ps1 -TestOnly` with the configured JDK 17, Android SDK 36 and Gradle 9.5.
- Reuse the intended signing identity for upgrades. Compare the APK certificate against the installed release before delivery. Keep signing material outside temporary build directories.
- Preserve connection settings, pairing and Obsidian listeners during plugin updates. Archive only the isolated test conversations created by the current run. Report emulator and physical-device coverage separately.

