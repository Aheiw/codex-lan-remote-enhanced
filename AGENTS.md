# Codex LAN Remote

Follow the user's global AGENTS.md directory and local-configuration conventions.

## Start and scope

- Read `docs/HANDOFF.md`, then `docs/STATUS.md` and the relevant `docs/ROADMAP.md` row. Check worktrees, branch, HEAD, staged and untracked changes. A release tag can be ahead of the development branch; compare untracked content too. Do not treat historical handoffs as current authorization.
- Work in the selected tree only. Local inspection, requested edits, synthetic tests and isolated checks in ignored directories are fine. Do not batch-stage, reset or clean existing work. Obtain explicit approval for staging or committing, changing worktrees/branches, merging, pushing, tagging, editing releases, publishing, installing, signing, rotating keys, connecting devices, live writes, interruptions and scheduled jobs.
- Project workflows live under `.agents/skills/codex-lan-{dev,release,optimize,diagnose}`. The distributed `phone-settings` skill is for plugin users, not project maintenance.

## Runtime boundaries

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

## Definition of done

- Run focused regression tests, `git diff --check` and `scripts/verify-project.ps1 -Mode Quick` with PowerShell 7. Include Standard for shared behavior, Compatibility for protocol changes, Package for packaging and ReleaseCheck before delivery. Never substitute a CI debug key or a personal build for public upgrade evidence.
- Update the authoritative page for changed facts: `STATUS` for current evidence, `ROADMAP` for pending acceptance, `CHANGELOG` for deliveries, `ARCHITECTURE` and `DECISIONS` for design, `COMPATIBILITY` for version or protocol changes, `KNOWN-ISSUES` for unresolved evidence, `PERFORMANCE` and linked reports for benchmarks. Keep `HANDOFF` short; revise `BUILD` or `CONFIGURATION` when commands or user steps change.
- Report exact checks and failures, untested environments and remaining approvals. Do not equate synthetic tests with device performance, a reachable gateway with live control, or a built artifact with a published release.

